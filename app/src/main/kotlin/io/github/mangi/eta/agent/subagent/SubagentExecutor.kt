package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.core.AppStrings
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行单次 `subagent` 工具调用：管理独立子上下文、过滤工具目录、实时镜像内部步骤，并向父 Agent 返回结构化摘要。
 */
internal class SubagentExecutor(
    private val conversationKey: String,
    private val parentController: AgentRunController,
    private val planProvider: (String?, String?) -> SubagentRuntimePlan,
    private val constrainConfig: (AgentModelClient.ModelConfig) -> AgentModelClient.ModelConfig,
    private val isSubagentAllowed: () -> Boolean,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val baseToolExecutor: AgentModelClient.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val mcpTools: JSONArray,
    private val executionContext: TerminalExecutionContext?,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    fun execute(
        parentRound: Int,
        toolCall: AgentModelClient.ToolCall,
    ): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent 参数必须是合法的 JSON 对象")

        val prompt = args.optString("prompt").trim()
        val description = args.optString("description").trim()
            .replace(Regex("\\s+"), " ")
            .takeUtf16Safe(120)
        if (prompt.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "prompt 不能为空")
        }
        if (description.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "description 不能为空")
        }

        val resumeId = args.optString("resume").trim()
        val requestedType = args.optString("subagent_type").trim().lowercase()
        val isResume = resumeId.isNotEmpty()

        if (isResume && requestedType.isNotEmpty()) {
            return errorResult(
                "RESUME_WITH_TYPE_UNAVAILABLE",
                "resume 续接已有 Subagent 时不得同时指定 subagent_type；请仅传递 resume 与 prompt。",
            )
        }

        val requestedGroupId = args.opt("model_group_id") as? String
        val preferredModelId = args.opt("preferred_model_id") as? String
        if ((args.has("model_group_id") && requestedGroupId.isNullOrBlank()) ||
            (args.has("preferred_model_id") && preferredModelId.isNullOrBlank())
        ) {
            return errorResult("INVALID_MODEL_ROUTING", "路由参数必须为非空字符串")
        }
        if (isResume && (requestedGroupId != null || preferredModelId != null)) {
            return errorResult("RESUME_WITH_ROUTING_UNAVAILABLE", "续接不能指定模型组或首选模型")
        }

        val plan = try {
            planProvider(requestedGroupId, preferredModelId)
        } catch (failure: IllegalArgumentException) {
            return errorResult("INVALID_MODEL_ROUTING", failure.message ?: "模型路由请求无效")
        } catch (failure: Exception) {
            parentController.throwIfCancelled()
            return errorResult("SUBAGENT_CONFIG_ERROR", failure.message ?: "无法加载 Subagent 模型配置")
        }
        if (plan.candidates.isEmpty()) {
            return errorResult("SUBAGENT_NO_ELIGIBLE_MODEL", "当前模型路由没有已启用且获授权的候选模型")
        }

        // Claim an existing session before waiting so concurrent resumes cannot queue on the same history.
        val existing = if (isResume) {
            val stored = SubagentSessionStore.get(conversationKey, resumeId)
                ?: return errorResult("SUBAGENT_NOT_FOUND", "未找到可续接的 Subagent：$resumeId")
            if (!stored.running.compareAndSet(false, true)) {
                return errorResult("SUBAGENT_ALREADY_RUNNING", "Subagent $resumeId 当前正在运行中，无法并发续接")
            }
            stored
        } else null
        try {
            return SubagentConcurrency.withPermit(plan.maxConcurrent, parentController) {
                if (!isSubagentAllowed()) {
                    return@withPermit errorResult("SUBAGENT_DISABLED", "Subagent 权限已关闭")
                }
                val candidates = if (existing == null) plan.candidates else {
                    // A fresh resolution must still authorize the exact previous model and connection config.
                    val previous = existing.lastCandidate
                    plan.candidates.filter { it == previous }
                }
                if (candidates.isEmpty()) {
                    return@withPermit errorResult(
                        "SUBAGENT_RESUME_MODEL_UNAVAILABLE",
                        "上次运行的模型配置已变更或不再获授权；请开启新子任务，旧历史不会发送。",
                    )
                }
                val entry = existing ?: SubagentSessionStore.create(
                    conversationKey,
                    SubagentProfile.resolve(
                        name = requestedType,
                        catalog = SubagentProfileCatalog.listAll(),
                        customRole = args.optString("role").trim(),
                        customTools = args.optJSONArray("tools").toStringList(),
                    ),
                )
                try {
                    runChild(parentRound, toolCall, entry, prompt, description, plan, candidates, isResume)
                } finally {
                    if (existing == null) entry.running.set(false)
                }
            }
        } finally {
            existing?.running?.set(false)
        }
    }

    private fun runChild(
        parentRound: Int,
        toolCall: AgentModelClient.ToolCall,
        entry: SubagentSessionStore.Entry,
        prompt: String,
        description: String,
        plan: SubagentRuntimePlan,
        candidates: List<SubagentRuntimePlan.Candidate>,
        isResume: Boolean,
    ): AgentModelClient.ToolResult {
        val profile = entry.profile
        val subagentId = entry.subagentId
        val priorHistory = entry.history
        val userMessage = AgentModelClient.buildUserHistoryMessage(prompt, emptyList())
        val childController = AgentRunController()
        var candidate = candidates.first()
        var providerSessionId = entry.providerSessionId ?: UUID.randomUUID().toString()
        val audit = JSONArray()
        var attemptAudit: JSONObject? = null
        val observedOutputOrTool = AtomicBoolean(false)
        val tracker = StepTracker(
            subagentId = subagentId,
            subagentType = profile.name,
            description = description,
            prompt = prompt.truncateWithEllipsis(MAX_SNAPSHOT_PROMPT_CHARS),
            model = candidate.modelLabel,
            resumed = isResume,
        )

        var lastEmitNanos = 0L
        var lastEmittedJson: String? = null
        val progressLock = Any()
        fun publishSnapshot(force: Boolean): String = synchronized(progressLock) {
            val now = nanoTime()
            if (!force && lastEmittedJson != null && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) {
                return@synchronized lastEmittedJson.orEmpty()
            }
            val encoded = tracker.snapshot().encodeForWire()
            if (!force && encoded == lastEmittedJson) return@synchronized encoded
            lastEmitNanos = now
            lastEmittedJson = encoded
            onProgress(
                AgentEvent.SubagentProgress(
                    round = parentRound,
                    toolCallId = toolCall.id,
                    subagentId = subagentId,
                    subagentType = profile.name,
                    snapshotJson = encoded,
                ),
            )
            encoded
        }

        fun resultFields(ok: Boolean) = JSONObject()
            .put("ok", ok)
            .put("subagent_id", subagentId)
            .put("subagent_type", profile.name)
            .put("description", description)
            .put("model", candidate.modelLabel)
            .put("provider_id", candidate.config.providerId)
            .apply {
                candidate.modelId?.let { put("model_id", it) }
                plan.groupId?.let { put("model_group_id", it) }
            }
            .put("routing_active", plan.routingActive)
            .put("model_attempts", audit)

        val childToolExecutor = AgentModelClient.ToolExecutor { subCall ->
            observedOutputOrTool.set(true)
            childController.throwIfCancelled()
            if (!profile.isToolAllowed(subCall.name)) {
                errorResult("SUBAGENT_TOOL_FORBIDDEN", "当前 Subagent (${profile.name}) 不允许调用工具 ${subCall.name}")
            } else {
                baseToolExecutor.execute(subCall)
            }
        }
        val filteredMcpTools = profile.filterTools(mcpTools)
        val controllerBinding = parentController.register(childController::cancel)

        try {
            // A legacy (non-routed) child likewise must not be replayed after producing output or calling tools.
            val maxAttempts = plan.maxAttempts
            var attempt = 1
            while (true) {
                parentController.throwIfCancelled()
                childController.throwIfCancelled()
                if (!isSubagentAllowed()) {
                    throw AgentModelFailure("SUBAGENT_DISABLED", false, "Subagent 权限已关闭")
                }
                observedOutputOrTool.set(false)
                val currentAudit = JSONObject()
                    .put("attempt", attempt)
                    .put("provider_id", candidate.config.providerId)
                    .put("model", candidate.config.model)
                    .apply { candidate.modelId?.let { put("model_id", it) } }
                attemptAudit = currentAudit
                audit.put(currentAudit)
                tracker.startAttempt(attempt, candidate.modelLabel, candidate.config.providerId, plan.groupId)
                publishSnapshot(force = true)
                val subagentConfig = constrainConfig(candidate.config).copy(
                    systemPrompt = profile.buildSystemPrompt(),
                    subagentTools = false,
                    hostedWebSearchEnabled = candidate.config.hostedWebSearchEnabled &&
                        (!plan.routingActive || profile.isToolAllowed("web_search")),
                )
                val response = try {
                    AgentModelClient.complete(
                        config = subagentConfig,
                        prompt = prompt,
                        toolExecutor = childToolExecutor,
                        history = priorHistory,
                        runController = childController,
                        skillContext = skillContext,
                        memoryContext = memoryContext,
                        additionalTools = filteredMcpTools,
                        executionContext = executionContext,
                        capabilitiesProvider = capabilitiesProvider,
                        sessionId = providerSessionId,
                        operationId = "${toolCall.id}-$subagentId-$attempt",
                        toolFilter = profile::filterTools,
                        modelRequestRetries = 0,
                        onEvent = { event ->
                            if (event.blocksSubagentRetry()) observedOutputOrTool.set(true)
                            publishSnapshot(force = tracker.onChildEvent(event))
                        },
                    )
                } catch (failure: AgentModelExecutionException) {
                    val classified = failure.cause as? AgentModelFailure
                    if (attempt >= maxAttempts || classified?.retryable != true ||
                        observedOutputOrTool.get() || failure.transcript.isNotEmpty() ||
                        failure.reasoningContent.isNotEmpty() || Thread.currentThread().isInterrupted
                    ) throw failure
                    childController.throwIfCancelled()
                    currentAudit.put("status", "retryable_failure").put("code", classified.code)
                    tracker.finishAttempt(attempt, SubagentStepSnapshot.STATUS_FAILED, classified.code)
                    publishSnapshot(force = true)
                    childController.awaitRetryDelay(2_000L shl (attempt - 1).coerceAtMost(2))
                    attempt += 1
                    val next = candidates[(attempt - 1).coerceAtMost(candidates.lastIndex)]
                    if (next != candidate) providerSessionId = UUID.randomUUID().toString()
                    candidate = next
                    continue
                }
                entry.saveHistory(priorHistory + userMessage + response.transcript, candidate, providerSessionId)
                currentAudit.put("status", "completed")
                tracker.finishAttempt(attempt, SubagentStepSnapshot.STATUS_SUCCESS)
                tracker.markCompleted(response.content)
                return AgentModelClient.ToolResult(
                    content = resultFields(true)
                        .put("status", SubagentActivitySnapshot.STATUS_COMPLETED)
                        .put("tool_calls", tracker.toolCount())
                        .put("summary", response.content)
                        .put("resume_hint", "可调用 subagent(resume=\"$subagentId\", prompt=\"...\", description=\"...\") 续接。")
                        .toString(),
                    command = publishSnapshot(force = true),
                )
            }
        } catch (failure: Exception) {
            val cancelled = parentController.isCancelled || childController.isCancelled || failure is AgentRunCancelledException
            val executionFailure = failure as? AgentModelExecutionException
            val cause = (executionFailure?.cause ?: failure)
            val code = (cause as? AgentModelFailure)?.code
            val partial = tracker.partialOutput()
            if (executionFailure != null && executionFailure.transcript.isNotEmpty()) {
                entry.saveHistory(priorHistory + userMessage + executionFailure.transcript, candidate, providerSessionId)
            }
            val errorMessage = if (cancelled) {
                AppStrings.get(R.string.subagent_status_stopped, "已停止")
            } else {
                failure.message ?: failure.javaClass.simpleName
            }
            val lastAudit = attemptAudit
            if (lastAudit != null && !lastAudit.has("status")) {
                lastAudit.put("status", if (cancelled) "cancelled" else "failed")
                code?.let { lastAudit.put("code", it) }
                tracker.finishAttempt(audit.length(), SubagentStepSnapshot.STATUS_FAILED, code)
            }
            if (cancelled) tracker.markCancelled(partial) else tracker.markFailed(errorMessage, partial)
            val terminalSnapshot = publishSnapshot(force = true)
            if (parentController.isCancelled) throw AgentRunCancelledException()
            return AgentModelClient.ToolResult(
                content = resultFields(false)
                    .put("code", if (cancelled) "SUBAGENT_CANCELLED" else if (code == "SUBAGENT_DISABLED") code else "SUBAGENT_FAILED")
                    .put("status", if (cancelled) SubagentActivitySnapshot.STATUS_CANCELLED else SubagentActivitySnapshot.STATUS_FAILED)
                    .put("message", errorMessage)
                    .apply {
                        if (partial.isNotBlank()) put("partial_output", partial)
                        if (!cancelled && entry.lastCandidate != null) {
                            put("resume_hint", "可调用 subagent(resume=\"$subagentId\", prompt=\"...\", description=\"...\") 续接。")
                        }
                    }
                    .toString(),
                command = terminalSnapshot,
            )
        } finally {
            controllerBinding.close()
        }
    }

    private val SubagentRuntimePlan.Candidate.modelLabel: String
        get() = config.modelDisplayName.ifBlank { config.model }

    private fun AgentEvent.blocksSubagentRetry(): Boolean = when (this) {
        is AgentEvent.AssistantBlockStart -> kind == AgentEvent.AssistantBlockKind.TOOL_CALL
        is AgentEvent.AssistantBlockDelta -> deltaChars > 0 || kind == AgentEvent.AssistantBlockKind.TOOL_CALL
        is AgentEvent.AssistantBlockEnd -> contentChars > 0 || kind == AgentEvent.AssistantBlockKind.TOOL_CALL
        is AgentEvent.AssistantReceived -> contentChars > 0 || reasoningContent.isNotEmpty() || toolNames.isNotEmpty()
        is AgentEvent.ToolStarted, is AgentEvent.ToolFinished,
        is AgentEvent.HostedToolStarted, is AgentEvent.HostedToolFinished,
        is AgentEvent.ContextCompaction -> true
        else -> false
    }

    fun executeProfileManagement(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent_profile 参数必须是合法的 JSON 对象")
        return when (val action = args.optString("action").trim().lowercase()) {
            "list" -> {
                val profiles = SubagentProfileCatalog.listAll()
                val items = JSONArray().also { array ->
                    profiles.forEach { profile ->
                        array.put(
                            JSONObject()
                                .put("name", profile.name)
                                .put("builtin", profile.builtin)
                                .put("description", profile.summary)
                                .put("when_to_use", profile.whenToUse)
                                .put("tools", JSONArray(profile.toolHighlights)),
                        )
                    }
                }
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "list")
                        .put("agents_dir", SubagentProfileCatalog.defaultAgentsDir().absolutePath)
                        .put("profiles", items)
                        .toString(),
                )
            }

            "get" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "get 需要提供 name")
                val profile = SubagentProfileCatalog.get(name)
                    ?: return errorResult("SUBAGENT_NOT_FOUND", "未找到 Subagent Profile：$name")
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "get")
                        .put("name", profile.name)
                        .put("builtin", profile.builtin)
                        .put("description", profile.summary)
                        .put("when_to_use", profile.whenToUse)
                        .put("tools", JSONArray(profile.toolHighlights))
                        .put("disallowed_tools", JSONArray(profile.disallowedTools.toList()))
                        .put("prompt", profile.roleInstruction)
                        .apply { profile.filePath?.let { put("file_path", it) } }
                        .toString(),
                )
            }

            "save" -> {
                val name = args.optString("name").trim().lowercase()
                val description = args.optString("description").trim()
                val whenToUse = args.optString("when_to_use").trim()
                val prompt = args.optString("prompt").trim()
                val tools = args.optJSONArray("tools").toStringList()
                val disallowedTools = args.optJSONArray("disallowed_tools").toStringList()
                runCatching {
                    SubagentProfileCatalog.saveCustomProfile(
                        name = name,
                        description = description,
                        whenToUse = whenToUse,
                        tools = tools,
                        disallowedTools = disallowedTools,
                        prompt = prompt,
                    )
                }.fold(
                    onSuccess = { saved ->
                        AgentModelClient.ToolResult(
                            content = JSONObject()
                                .put("ok", true)
                                .put("action", "save")
                                .put("name", saved.name)
                                .put("description", saved.summary)
                                .put("tools", JSONArray(saved.toolHighlights))
                                .put("file_path", saved.filePath.orEmpty())
                                .put("message", "已保存自定义 Subagent \"${saved.name}\"，现在可直接通过 subagent(subagent_type=\"${saved.name}\", ...) 调用。")
                                .toString(),
                        )
                    },
                    onFailure = { error ->
                        errorResult("SUBAGENT_SAVE_FAILED", error.message ?: "保存自定义 Subagent 失败")
                    },
                )
            }

            "delete" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "delete 需要提供 name")
                if (name in SubagentProfile.BUILTIN_NAMES) {
                    return errorResult("BUILTIN_SUBAGENT_IMMUTABLE", "内置 Subagent ($name) 不可删除")
                }
                val deleted = SubagentProfileCatalog.deleteCustomProfile(name)
                if (!deleted) {
                    return errorResult("SUBAGENT_NOT_FOUND", "未找到可删除的自定义 Subagent：$name")
                }
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "delete")
                        .put("name", name)
                        .toString(),
                )
            }

            else -> errorResult("INVALID_ARGUMENTS", "未知的 action：$action（可选：list, get, save, delete）")
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length())
            .mapNotNull { optString(it)?.trim()?.takeIf(String::isNotEmpty) }
    }

    private fun errorResult(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private class StepTracker(
        private val subagentId: String,
        private val subagentType: String,
        private val description: String,
        private val prompt: String,
        private var model: String,
        private val resumed: Boolean,
    ) {
        private val lock = Any()
        private val steps = mutableListOf<SubagentStepSnapshot>()

        fun startAttempt(index: Int, model: String, providerId: String, groupId: String?) = synchronized(lock) {
            this.model = model
            steps += SubagentStepSnapshot(
                id = "route-$index",
                kind = "model_attempt",
                title = model.takeUtf16Safe(120),
                detail = listOfNotNull(providerId.takeIf { it.isNotBlank() }, groupId)
                    .joinToString(" · ").takeUtf16Safe(160),
            )
        }

        fun finishAttempt(index: Int, status: String, code: String? = null) = synchronized(lock) {
            val position = steps.indexOfLast { it.id == "route-$index" }
            if (position >= 0) {
                val step = steps[position]
                steps[position] = step.copy(
                    status = status,
                    detail = listOfNotNull(step.detail.takeIf { it.isNotBlank() }, code).joinToString(" · "),
                )
            }
        }

        private var totalToolSteps = 0
        private var status = SubagentActivitySnapshot.STATUS_RUNNING
        private var currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
        private val roundTexts = linkedMapOf<Int, StringBuilder>()
        private var finalOutput = ""
        private var errorText: String? = null
        private var latestTurnUsage: AgentTokenUsage? = null
        private var pendingStepUsage: AgentTokenUsage? = null
        private var compactionInputTokens = 0
        private var compactionCachedTokens = 0
        private var compactionCacheWriteTokens = 0
        private var compactionOutputTokens = 0
        private var compactionReasoningTokens = 0
        private var compactionLlmMs = 0L

        fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
            when (event) {
                is AgentEvent.RoundStarted -> {
                    pendingStepUsage = null
                    currentAction = if (event.round <= 1) {
                        AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                    } else {
                        AppStrings.get(R.string.subagent_i18n_action_thinking_round, "第 %1\$d 轮思考…", event.round)
                    }
                    true
                }

                is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (current.detail + event.delta).takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        } else {
                            steps += SubagentStepSnapshot(
                                id = stepId,
                                kind = SubagentStepSnapshot.KIND_THINKING,
                                title = AppStrings.get(R.string.subagent_i18n_step_thinking, "思考"),
                                detail = event.delta.takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        }
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_thinking, "正在思考…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        roundTexts.getOrPut(event.round) { StringBuilder() }.append(event.delta)
                        currentAction = AppStrings.get(R.string.subagent_i18n_action_summarizing, "正在整理汇报…")
                        false
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (event.replacementContent ?: current.detail)
                                    .trim()
                                    .takeLastUtf16Safe(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_SUCCESS,
                            )
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        if (event.replacementContent != null) {
                            roundTexts[event.round] = StringBuilder(event.replacementContent)
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.ToolStarted -> {
                    finishRunningThinkingSteps()
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val title = event.argsPreview.ifBlank { event.name }
                    val detail = event.command?.trim().orEmpty().takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                    if (steps.none { it.id == stepId }) {
                        totalToolSteps += 1
                        steps += SubagentStepSnapshot(
                            id = stepId,
                            kind = SubagentStepSnapshot.KIND_TOOL,
                            title = title,
                            detail = detail,
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                            toolName = event.name,
                        )
                    }
                    currentAction = title
                    true
                }

                is AgentEvent.ToolFinished -> {
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val existingIndex = steps.indexOfLast { it.id == stepId }
                    val stepStatus = if (event.success == false) {
                        SubagentStepSnapshot.STATUS_FAILED
                    } else {
                        SubagentStepSnapshot.STATUS_SUCCESS
                    }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        val combinedDetail = listOfNotNull(
                            current.detail.takeIf { it.isNotBlank() },
                            event.resultSummary.trim().takeIf { it.isNotBlank() },
                        ).joinToString("\n").takeUtf16Safe(MAX_STEP_DETAIL_CHARS)
                        steps[existingIndex] = current.copy(
                            status = stepStatus,
                            detail = combinedDetail,
                        )
                    }
                    currentAction = AppStrings.get(R.string.subagent_i18n_action_analyzing, "正在分析结果…")
                    true
                }

                is AgentEvent.UsageReceived -> {
                    if (event.usage.stepCount != null) {
                        latestTurnUsage = event.usage
                        pendingStepUsage = null
                    } else {
                        pendingStepUsage = event.usage
                    }
                    false
                }

                is AgentEvent.ContextCompaction -> {
                    if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                        event.usage?.let { usage ->
                            compactionInputTokens += usage.inputTokens ?: 0
                            compactionCachedTokens += usage.cachedTokens ?: 0
                            compactionCacheWriteTokens += usage.cacheWriteTokens ?: 0
                            compactionOutputTokens += usage.outputTokens ?: 0
                            compactionReasoningTokens += usage.reasoningTokens ?: 0
                            compactionLlmMs += usage.llmMs ?: 0L
                        }
                    }
                    false
                }

                else -> false
            }
        }

        fun markCompleted(content: String) = synchronized(lock) {
            finishRunningThinkingSteps()
            status = SubagentActivitySnapshot.STATUS_COMPLETED
            finalOutput = content.trim().takeUtf16Safe(MAX_OUTPUT_CHARS)
            val tools = toolCount()
            currentAction = if (tools > 0) {
                AppStrings.get(R.string.subagent_completed_with_tools, "完成 · %1\$d 次工具调用", tools)
            } else {
                AppStrings.get(R.string.subagent_status_completed, "完成")
            }
        }

        fun markFailed(error: String, partial: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_FAILED
            errorText = error.takeUtf16Safe(1_000)
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_OUTPUT_CHARS)
            currentAction = error.lineSequence().firstOrNull()?.takeUtf16Safe(80)
                ?: AppStrings.get(R.string.subagent_i18n_action_failed, "执行失败")
        }

        fun markCancelled(partial: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_CANCELLED
            val stopped = AppStrings.get(R.string.subagent_status_stopped, "已停止")
            errorText = stopped
            if (partial.isNotBlank()) finalOutput = partial.takeUtf16Safe(MAX_OUTPUT_CHARS)
            currentAction = stopped
        }

        fun partialOutput(): String = synchronized(lock) {
            if (finalOutput.isNotBlank()) return finalOutput
            roundTexts.values
                .map { it.toString().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
                .takeLastUtf16Safe(MAX_OUTPUT_CHARS)
        }

        fun toolCount(): Int = synchronized(lock) {
            totalToolSteps
        }

        fun snapshot(): SubagentActivitySnapshot = synchronized(lock) {
            val liveOutput = if (finalOutput.isNotBlank()) {
                finalOutput
            } else {
                roundTexts.values.lastOrNull()?.toString()?.trim().orEmpty().takeLastUtf16Safe(MAX_OUTPUT_CHARS)
            }
            val settled = latestTurnUsage
            val pending = pendingStepUsage
            val totalInput = (settled?.inputTokens ?: 0) + (pending?.inputTokens ?: 0) + compactionInputTokens
            val totalCached = (settled?.cachedTokens ?: 0) + (pending?.cachedTokens ?: 0) + compactionCachedTokens
            val totalCacheWrite = (settled?.cacheWriteTokens ?: 0) + (pending?.cacheWriteTokens ?: 0) + compactionCacheWriteTokens
            val totalOutput = (settled?.outputTokens ?: 0) + (pending?.outputTokens ?: 0) + compactionOutputTokens
            val totalReasoning = (settled?.reasoningTokens ?: 0) + (pending?.reasoningTokens ?: 0) + compactionReasoningTokens
            val totalLlmMs = (settled?.llmMs ?: 0L) + (pending?.llmMs ?: 0L) + compactionLlmMs
            val usageSnapshot = if (
                totalInput > 0 || totalCached > 0 || totalCacheWrite > 0 || totalOutput > 0 || totalLlmMs > 0L
            ) {
                SubagentUsageSnapshot(
                    inputTokens = totalInput,
                    cachedTokens = totalCached,
                    cacheWriteTokens = totalCacheWrite,
                    outputTokens = totalOutput,
                    reasoningTokens = totalReasoning,
                    llmMs = totalLlmMs,
                )
            } else null
            val retainedSteps = steps.takeLast(MAX_STEPS)
            SubagentActivitySnapshot(
                subagentId = subagentId,
                subagentType = subagentType,
                description = description,
                prompt = prompt,
                model = model,
                resumed = resumed,
                status = status,
                currentAction = currentAction,
                steps = retainedSteps,
                output = liveOutput,
                error = errorText,
                usage = usageSnapshot,
                totalToolSteps = totalToolSteps,
                omittedSteps = (steps.size - retainedSteps.size).coerceAtLeast(0),
            )
        }

        private fun finishRunningThinkingSteps() {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                    step.status == SubagentStepSnapshot.STATUS_RUNNING
                ) {
                    steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
                }
            }
        }

        private fun finishAllRunningSteps(terminalStatus: String) {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                    steps[index] = step.copy(status = terminalStatus)
                }
            }
        }
    }

    companion object {
        private const val PROGRESS_THROTTLE_NANOS = 200_000_000L
        private const val MAX_SNAPSHOT_PROMPT_CHARS = 4_000
        private const val MAX_STEP_DETAIL_CHARS = 2_000
        private const val MAX_OUTPUT_CHARS = 12_000
        private const val MAX_STEPS = 48
    }
}
