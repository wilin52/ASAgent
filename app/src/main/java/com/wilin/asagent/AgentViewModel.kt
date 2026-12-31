package com.wilin.asagent

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class Phase { IDLE, DECIDING, REPLANNING, CLARIFY, APPROVE, STOPPED, PLAN, RECOVERED, UNKNOWN, PARSING, CONFIRM, READY, EXECUTING, ANSWERED, HANDLED, FAILED, CONFIG, CANCELLED }

internal data class AgentState(
    val id: String = "",
    val input: String = "",
    val phase: Phase = Phase.IDLE,
    val status: String = "就绪",
    val intent: AgentIntent? = null,
    val source: RouteSource? = null,
    val result: ToolResult? = null,
    val provider: String = "",
    val plan: AgentPlan? = null,
    val dynamic: Boolean = false,
    val events: List<String> = emptyList(),
    val cloudOnly: Boolean = false
) {
    val dispatchKey get() = plan?.let { "$id/${it.index}" } ?: id
    val planning get() = plan != null && phase !in setOf(Phase.ANSWERED, Phase.HANDLED)
    val restored get() = phase == Phase.RECOVERED || phase == Phase.UNKNOWN
    val busy get() = phase == Phase.DECIDING || phase == Phase.REPLANNING || phase == Phase.PARSING || phase == Phase.READY || phase == Phase.EXECUTING
}

internal class AgentViewModel @JvmOverloads constructor(
    application: Application,
    planningModel: PlanningModel? = null,
    private val lifetimeMs: Long = 180_000L
) : AndroidViewModel(application) {
    private val routing = application.getSharedPreferences("routing", Application.MODE_PRIVATE)
    private val cloudPreference = MutableStateFlow(routing.getBoolean("adaptive", false))
    val adaptiveCloud = cloudPreference.asStateFlow()

    fun setAdaptiveCloud(enabled: Boolean) {
        routing.edit().putBoolean("adaptive", enabled).apply()
        cloudPreference.value = enabled
    }

    private val monitor = PerformanceMonitor()
    private val benchmark = ModelBenchmark(application)
    private val tasks = TaskRepository(application)
    val performance = monitor.samples
    val benchmarkState = benchmark.state
    val history = benchmark.history
    val contextProvider = ContextProvider(application)
    val embeddings = EmbeddingEngine(application)
    val trace = TraceManager()
    private val gateway = AndroidModelGateway(application, monitor)
    // A blocking JNI or HTTP call can outlive cancellation. Await it from the
    // session so its deadline can close the UI without waiting for native cleanup.
    private val planner = PlanningModel { payload, provider ->
        val request = viewModelScope.async { (planningModel ?: gateway).decide(payload, provider) }
        try {
            request.await()
        } finally {
            request.cancel()
        }
    }
    private val agent = AgentOrchestrator(gateway, MemoryRetriever(embeddings))
    private var session: ReactSession? = null
    private var expiry: Job? = null
    private var deadline = 0L

    private val measuring = MutableStateFlow(false)
    val measuringEmbedding = measuring.asStateFlow()
    private val report = MutableStateFlow("")
    val embeddingReport = report.asStateFlow()
    private var experiment: Job? = null
    private val benchBusy get() = benchmarkState.value.running || measuring.value

    fun configureEmbedding(uri: android.net.Uri?, download: Boolean = false) {
        experiment {
            embeddings.configure(uri, download)
            ""
        }
    }

    init {
        viewModelScope.launch { embeddings.restoreCalibration() }
    }

    fun resetThreshold() = experiment {
        embeddings.resetThreshold()
        "已恢复默认阈值"
    }

    fun measureEmbedding(power: Boolean, calibrate: Boolean = false, rounds: Int = 1, compareThreads: Boolean = false) {
        experiment {
            val policy = PowerOptimizer.policy(getApplication())
            check(!policy.hot && !policy.lowMemory) { "设备过热或内存紧张，稍后重试" }
            EmbeddingBenchmark(getApplication(), embeddings).run(power, calibrate, rounds, compareThreads) { report.value = it }
        }
    }

    fun stopExperiment() { experiment?.cancel() }

    private fun experiment(block: suspend () -> String) {
        if (benchBusy || current.value.busy) return
        experiment = viewModelScope.launch {
            measuring.value = true
            report.value = "处理中…"
            try {
                report.value = block()
            } catch (e: CancellationException) {
                report.value = "已取消"
                throw e
            } catch (e: Exception) {
                report.value = "未完成 · ${e.message ?: e.javaClass.simpleName}"
            } finally {
                measuring.value = false
            }
        }
    }

    private val current = MutableStateFlow(tasks.restore())
    val state = current.asStateFlow()
    private var job: Job? = null
    val feedback = FeedbackManager(application)
    private val memory = AgentMemory(application)
    private val contextEngine = ContextEngine()
    private val evaluator = AgentEvaluator()
    val preferences = memory.state
    val metrics = evaluator.metrics
    private val rows = MutableStateFlow<List<ReplayRow>>(emptyList())
    val replayRows = rows.asStateFlow()

    fun savePreferences(value: Preferences) {
        memory.save(value)
        viewModelScope.launch { embeddings.invalidate() }
        if (session != null || current.value.intent is AgentIntent.PlaceChoices || current.value.phase == Phase.PARSING) clearTask()
        contextEngine.forget()
    }

    private var replayJob: Job? = null

    fun runBenchmark(candidate: android.net.Uri? = null) {
        if (!current.value.busy && !benchBusy) {
            val personal = feedback.entries.value.filter { it.included }.map { it.toCase() }
            viewModelScope.launch { benchmark.run(candidate, personal) }
        }
    }

    fun stopBenchmark() = benchmark.stop()

    fun resetMetrics() {
        if (benchBusy) return
        benchmark.reset()
        monitor.clear()
        replayJob?.cancel()
        evaluator.reset()
        rows.value = emptyList()
    }

    fun replay() {
        if (replayJob?.isActive != true) replayJob = viewModelScope.launch { rows.value = evaluator.replay() }
    }

    fun submit(text: String?, provider: String, cloudOnly: Boolean = false) {
        if (current.value.busy || current.value.restored || current.value.planning || benchBusy) return
        val input = text?.trim().orEmpty()
        if (input.isEmpty()) return notice("没有识别到语音，请重试")
        session?.let { run ->
            if (current.value.phase == Phase.CLARIFY && !cloudOnly && valid(run)) {
                try {
                    run.reply(input)
                    decide(run)
                } catch (error: PlanStop) {
                    notice(error.message.orEmpty())
                }
            }
            return
        }
        val id = System.currentTimeMillis().toString()
        if (!cloudOnly) AgentPlanner.dynamicPrefix.find(input)?.let { prefix ->
            val goal = input.drop(prefix.value.length).trim()
            if (goal.length !in 1..512 || parseWeChatMessage(goal) != null)
                return notice("请提供 1 到 512 字的规划目标，不含微信草稿")
            val cloud = prefix.groupValues[1] == "云端规划"
            val prior = if (prefix.groupValues[1] == "继续规划") {
                contextEngine.priorPlan()?.takeIf { preferences.value.enabled }
                    ?: return notice("没有可用的近期本地规划，请重新提供目标")
            } else null
            contextEngine.clearPlan()
            trace.start(id, "动态规划")
            tasks.clear()
            AgentDebugLog.startSession(getApplication(), "动态规划", id)
            current.value = AgentState(id, input, provider = provider, dynamic = true, cloudOnly = cloud,
                source = if (cloud) RouteSource.CLOUD else RouteSource.LOCAL, phase = Phase.DECIDING)
            val run = ReactSession(goal, if (cloud) provider else null, planner, prior = prior)
            session = run
            deadline = SystemClock.elapsedRealtime() + lifetimeMs
            expiry = viewModelScope.launch {
                delay(lifetimeMs)
                if (session === run) endDynamic("规划总时限已到，请重新提交")
            }
            return decide(run)
        }
        trace.start(id, "指令拆分")
        val plan = try {
            if (cloudOnly) null else AgentPlanner.plan(input)
        } catch (error: IllegalArgumentException) {
            trace.finish("规划失败")
            return notice(error.message ?: "请检查步骤")
        }
        trace.enter("创建运行记录")
        AgentDebugLog.startSession(getApplication(), if (plan == null) input else "多步骤任务", id)
        val task = AgentState(id, input, provider = provider, cloudOnly = cloudOnly, plan = plan)
        if (plan == null) resolveStep(task)
        else publishPlan(task.copy(phase = Phase.PLAN, status = "请核对步骤后开始"))
    }

    private fun valid(run: ReactSession): Boolean {
        if (session !== run) return false
        if (SystemClock.elapsedRealtime() < deadline) return true
        endDynamic("规划总时限已到，请重新提交")
        return false
    }

    private fun endDynamic(message: String, answer: String? = null) {
        val run = session ?: return
        session = null
        expiry?.cancel()
        job?.cancel()
        tasks.clear()
        if (answer != null && run.provider == null && preferences.value.enabled)
            contextEngine.rememberPlan(run.summary)
        trace.finish(if (answer == null) "规划失败" else "完成")
        current.value = current.value.copy(phase = if (answer == null) Phase.STOPPED else Phase.ANSWERED,
            events = run.transcript, status = message, intent = answer?.let { AgentIntent.Answer(it) })
    }

    private fun decide(run: ReactSession, retry: Boolean = false) {
        if (!valid(run)) return
        val waiting = current.value.copy(phase = if (retry) Phase.REPLANNING else Phase.DECIDING,
            status = if (retry) "工具不可用，正在重规划" else "正在规划下一步…",
            events = run.transcript, intent = null, result = null)
        current.value = waiting
        trace.enter(if (retry) "自动重规划" else "动态决策", step = run.step + 1)
        job = viewModelScope.launch {
            try {
                val situation = contextProvider.capture()
                if (!valid(run)) return@launch
                if (run.provider == null && (situation.power.hot || situation.power.lowMemory))
                    throw PlanStop("设备过热或内存不足，已暂停本地规划")
                if (run.provider != null && situation.network == NetworkState.OFFLINE)
                    throw PlanStop("离线时无法使用云端规划")
                val decision = run.next({ contextProvider.capture().time }) {
                    ensureActive()
                    trace.enter(it, step = if (it == "读取时间") run.step else run.step + 1)
                }
                ensureActive()
                if (!valid(run)) return@launch
                val updated = waiting.copy(events = run.transcript)
                when (decision) {
                    is Decision.Finish -> endDynamic("规划结束 · 工具结果以执行记录为准", decision.text)
                    is Decision.Ask -> {
                        trace.enter("等待用户补充", true)
                        current.value = updated.copy(phase = Phase.CLARIFY, status = decision.text)
                    }
                    is Decision.Call -> {
                        trace.enter("等待动作确认", true, run.step)
                        current.value = updated.copy(phase = Phase.APPROVE, intent = decision.action,
                            status = "第 " + run.step + " 步 · " + decision.label)
                    }
                    Decision.Time -> error("时间查询在会话内处理")
                }
            } catch (error: TimeoutCancellationException) {
                if (session === run) endDynamic("模型决策超时")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (session === run) endDynamic(when (error) {
                    is PlanStop -> error.message.orEmpty()
                    is MissingConfig -> "请先配置云端模型密钥"
                    else -> "规划中止，请检查模型或网络"
                })
            }
        }
    }

    fun approveAction() {
        val run = session ?: return
        if (current.value.phase == Phase.APPROVE && !benchBusy && valid(run))
            update(Phase.READY, "已确认，等待工具执行")
    }

    private fun publishPlan(task: AgentState) {
        tasks.save(task)
        trace.enter("等待开始步骤", true, (task.plan?.index ?: 0) + 1)
        current.value = task
    }

    fun continuePlan() {
        val task = current.value
        if (task.plan == null || benchBusy ||
            task.phase !in setOf(Phase.PLAN, Phase.CONFIG, Phase.FAILED)) return
        resolveStep(task)
    }

    private fun resolveStep(request: AgentState) {
        trace.resume(request.id, "任务快照", (request.plan?.index ?: 0) + 1)
        val task = request.copy(phase = Phase.PARSING, status = "正在解析指令…",
            source = null, intent = null, result = null)
        val input = task.plan?.current ?: task.input
        tasks.save(task)
        current.value = task
        task.plan?.let { AgentDebugLog.add(getApplication(), "解析步骤 ${it.index + 1}/${it.steps.size}") }
        job = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            var source = RouteSource.RULE
            fun record(valid: Boolean) = evaluator.resolved(source, SystemClock.elapsedRealtime() - started, valid)
            try {
                trace.enter("情景采集")
                val situation = contextProvider.capture()
                val snapshot = contextEngine.snapshot(preferences.value, adaptiveCloud.value, situation)
                val intent = agent.resolve(input, task.provider, task.cloudOnly, snapshot, trace) { step ->
                    ensureActive()
                    trace.enter(step.label)
                    source = step
                    current.value = current.value.copy(source = step, status = "正在解析 · ${step.label}")
                }
                ensureActive()
                trace.enter("结果分发")
                record(intent !is AgentIntent.Invalid)
                AgentDebugLog.add(getApplication(), "解析来源 · ${source.label}")

                when (intent) {
                    is AgentIntent.PlaceChoices -> update(Phase.CONFIRM, "找到相近地点，请选择目的地", intent)
                    is AgentIntent.Answer -> update(Phase.ANSWERED, "已返回回答", intent)
                    is AgentIntent.Invalid -> update(Phase.FAILED, intent.reason, intent)
                    is AgentIntent.Reminder -> update(Phase.CONFIRM, "请确认提醒内容和时间", intent)
                    is AgentIntent.Action -> update(Phase.READY, "准备执行", intent)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: MissingConfig) {
                ensureActive()
                record(false)
                update(Phase.CONFIG, "请先配置 ${error.provider} API Key")
            } catch (error: Exception) {
                ensureActive()
                record(false)
                update(Phase.FAILED, "请求失败（${error.javaClass.simpleName}），请检查网络和模型配置")
            }
        }
    }

    fun runShortcut(action: AgentIntent.Action) {
        if (session != null) return
        if (current.value.busy || current.value.restored || current.value.planning || benchBusy) return
        val id = AgentDebugLog.startSession(getApplication(), "手动操作")
        trace.start(id, "快捷操作")
        val task = AgentState(id, phase = Phase.READY, status = "准备执行", intent = action)
        tasks.save(task)
        current.value = task
    }

    fun resumeTask() {
        val task = current.value
        if (task.phase != Phase.RECOVERED || benchBusy) return
        if (task.intent is AgentIntent.Reminder || task.intent is AgentIntent.Navigate) {
            update(Phase.READY, "正在继续任务")
        } else {
            resolveStep(task)
        }
    }

    fun choosePlace(route: AgentIntent.Navigate) {
        val task = current.value
        val choices = task.intent as? AgentIntent.PlaceChoices ?: return
        if (task.phase != Phase.CONFIRM || benchBusy || (route !in choices.options && route != choices.literal)) return
        update(Phase.READY, "正在打开已确认的路线", route)
    }

    fun confirmReminder() {
        val task = current.value
        if (!benchBusy && task.intent is AgentIntent.Reminder &&
            (task.phase == Phase.CONFIRM || task.result is ToolResult.NeedsPermission)) {
            update(Phase.READY, "正在登记提醒")
        }
    }

    fun reopenMap() {
        val task = current.value
        if (!task.dynamic && !benchBusy && !task.busy && !task.restored && task.intent is AgentIntent.Navigate) update(Phase.READY, "重新打开高德")
    }

    suspend fun executePending(id: String, tool: Tool) {
        val task = current.value
        if (task.id != id || task.phase != Phase.READY) return
        val action = task.intent as? AgentIntent.Action ?: return
        val run = session
        if (task.dynamic && (run == null || !valid(run))) return
        trace.enter("执行前持久化")
        val marked = tasks.markDispatch(task.dispatchKey)
        if (current.value !== task || (run != null && !valid(run))) return
        if (!marked) {
            if (run != null) return endDynamic("无法保存执行标记，已停止")
            update(Phase.FAILED, "无法保存任务执行状态，已停止操作")
            return
        }
        update(Phase.EXECUTING, "正在执行 ${action.javaClass.simpleName}")
        trace.enter("工具调用")
        val result = try {
            agent.execute(action, tool)
        } catch (error: Exception) {
            if (run != null) endDynamic("工具结果未知，请核对，已停止")
            else update(Phase.FAILED, "工具执行异常")
            if (error is CancellationException) throw error
            return
        }
        trace.enter("结果处理")
        evaluator.executed(result)
        if (result is ToolResult.Launched && action is AgentIntent.Navigate && preferences.value.enabled) {
            contextEngine.launched(action)
        }
        if (run != null) {
            if (!valid(run)) return
            trace.enter("观察工具结果")
            try {
                run.accept(action, result)
                decide(run, retry = result is ToolResult.Unavailable)
            } catch (error: PlanStop) {
                endDynamic(error.message.orEmpty())
            }
            return
        }
        val phase = when (result) {
            is ToolResult.Launched, is ToolResult.Scheduled -> Phase.HANDLED
            else -> Phase.FAILED
        }
        val completed = task.copy(phase = phase, status = result.message, result = result)
        finishStep(completed)
        AgentDebugLog.add(getApplication(), "工具返回 ${result.javaClass.simpleName}")
    }

    private fun finishStep(task: AgentState) {
        val plan = task.plan
        val succeeded = task.phase == Phase.HANDLED || task.phase == Phase.ANSWERED
        if (succeeded && plan != null && plan.hasNext) {
            val feedback = (task.intent as? AgentIntent.Answer)?.text ?: task.status
            publishPlan(task.copy(phase = Phase.PLAN, plan = plan.next(), intent = null,
                result = null, status = "$feedback · 可继续下一步"))
            return
        }
        if ((!succeeded && plan != null) ||
            (task.result is ToolResult.NeedsPermission && task.intent is AgentIntent.Reminder)) {
            tasks.save(task)
        } else tasks.clear()
        trace.finish(if (succeeded) "完成" else if (task.phase == Phase.CONFIG) "缺少配置" else "失败")
        current.value = task
    }

    fun clearTask() {
        if (current.value.dynamic) contextEngine.clearPlan()
        session = null
        expiry?.cancel()
        trace.finish("已取消")
        job?.cancel()
        tasks.clear()
        current.value = AgentState(phase = Phase.CANCELLED, status = "已关闭当前任务")
    }

    fun notice(message: String) {
        if (!current.value.busy && current.value.phase != Phase.APPROVE) current.value = current.value.copy(status = message)
    }

    private fun update(phase: Phase, status: String, intent: AgentIntent? = current.value.intent) {
        val next = current.value.copy(phase = phase, status = status, intent = intent, result = null)
        when (phase) {
            Phase.READY, Phase.CONFIRM -> {
                trace.resume(next.id, "保存执行状态", session?.step ?: ((next.plan?.index ?: 0) + 1))
                if (!next.dynamic) tasks.save(next)
                if (phase == Phase.CONFIRM) trace.enter("等待用户确认", true)
                else trace.enter("等待工具调度")
            }
            Phase.EXECUTING -> Unit
            else -> {
                finishStep(next)
                AgentDebugLog.add(getApplication(), status)
                return
            }
        }
        current.value = next
        AgentDebugLog.add(getApplication(), status)
    }
}
