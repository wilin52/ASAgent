package com.wilin.asagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Rules and remembered places have already been resolved at this boundary. */
internal class ModelRouter(private val models: ModelGateway) {
    suspend fun resolve(
        text: String, provider: String, cloudOnly: Boolean, context: TaskContext,
        route: AgentIntent.Navigate?, trace: TraceManager?, progress: (RouteSource) -> Unit
    ): AgentIntent {
        val offline = context.situation?.network == NetworkState.OFFLINE
        suspend fun cloud(source: RouteSource): AgentIntent {
            if (offline) {
                progress(RouteSource.OFFLINE)
                return AgentIntent.Invalid("当前离线，无法调用云端，请联网后重试")
            }
            progress(source)
            val raw = models.cloud(text, provider)
            currentCoroutineContext().ensureActive()
            trace?.enter("云端输出解析")
            return when (val result = AgentIntentParser.fromModel(raw)) {
                is AgentIntent.Navigate -> context.personalize(result, text)
                is AgentIntent.Invalid -> if ('{' !in raw && raw.isNotBlank()) AgentIntent.Answer(raw) else result
                else -> result
            }
        }
        if (cloudOnly) return cloud(RouteSource.CLOUD)
        val installed = models.hasLocal()
        if (context.lowMemory && installed) {
            progress(RouteSource.LOW_MEMORY)
            if (route != null) return context.personalize(route, text)
            if (context.adaptiveCloud) return cloud(RouteSource.LOW_MEMORY_CLOUD)
            return AgentIntent.Invalid("系统内存紧张，已暂停本地推理。请稍后重试或手动发送到云端")
        }
        if (route != null && (context.powerSave || context.hot || !installed)) {
            progress(when {
                context.hot -> RouteSource.THERMAL
                context.powerSave -> RouteSource.POWER
                else -> RouteSource.FALLBACK
            })
            return context.personalize(route, text)
        }

        if (!installed) return cloud(RouteSource.CLOUD)
        val complex = text.length >= 120 || listOf("详细分析", "对比一下", "总结以下", "逐步解释").any(text::contains)
        val preferCloud = !offline && context.situation?.metered != true && route == null && context.adaptiveCloud && (complex || context.hot || context.powerSave)
        if (preferCloud) {
            val first = attempt {
                cloud(when {
                    context.hot -> RouteSource.HOT_CLOUD
                    context.powerSave -> RouteSource.SAVE_CLOUD
                    else -> RouteSource.COMPLEX
                })
            }
            if (first != null && first !is AgentIntent.Invalid) return first
        }
        progress(if (preferCloud) RouteSource.LOCAL_RETRY else RouteSource.LOCAL)
        val local = attempt {
            val raw = models.local(text)
            currentCoroutineContext().ensureActive()
            trace?.enter("本地输出解析")
            raw?.let(AgentIntentParser::fromModel)
        }
        if (local is AgentIntent.Navigate) return context.personalize(local, text)
        if (route != null) {
            progress(RouteSource.FALLBACK)
            return context.personalize(route, text)
        }
        if (local != null && local !is AgentIntent.Invalid) return local
        if (preferCloud) return AgentIntent.Invalid("云端与本地均未能处理，请检查模型设置")
        return cloud(RouteSource.CLOUD)
    }

    private suspend fun attempt(block: suspend () -> AgentIntent?): AgentIntent? {
        val result = try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        return result
    }
}
