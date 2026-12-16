package com.scenecue.domain.live

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Receives Live analysis lifecycle events without exposing mutable state directly. */
interface LiveAnalysisSink {
    fun onLiveAnalysisStarted(context: LiveShotContext, providerId: String)
    fun onLiveAnalysisSucceeded(
        context: LiveShotContext,
        analysis: LiveAnalysis,
        providerId: String
    )
    fun onLiveAnalysisFailed(
        context: LiveShotContext,
        code: String,
        message: String,
        providerId: String
    )
}

/**
 * Single-request scheduler for G1 Live analysis.
 *
 * Invariants:
 *  - at most one request is in flight;
 *  - requests start at least [minRequestIntervalMs] apart;
 *  - while a request is in flight only the latest pending frame is kept;
 *  - a shot/plan context change cancels the in-flight request and drops pending frames;
 *  - late completions from an older generation are discarded before reaching the sink.
 */
class LiveAnalysisCoordinator(
    private val provider: LiveAnalysisProvider,
    private val sink: LiveAnalysisSink,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val minRequestIntervalMs: Long = 1_000L,
    private val requestTimeoutMs: Long = 20_000L,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val lock = Any()
    private var closed = false
    private var generation = 0L
    private var activeShotContext: LiveShotContext? = null
    private var pendingFrame: LiveFrame? = null
    private var pendingContext: LiveShotContext? = null
    private var inFlightJob: Job? = null
    private var throttleJob: Job? = null
    private var lastRequestStartedAtMs: Long? = null

    fun submit(frame: LiveFrame, context: LiveShotContext) {
        val jobsToCancel = mutableListOf<Job>()
        var jobToStart: Job? = null
        synchronized(lock) {
            if (closed) return
            val currentShot = activeShotContext
            if (currentShot != null && !currentShot.sameShot(context)) {
                generation += 1
                inFlightJob?.let { jobsToCancel += it }
                inFlightJob = null
                throttleJob?.let { jobsToCancel += it }
                throttleJob = null
                pendingFrame = null
                pendingContext = null
                lastRequestStartedAtMs = null
            }
            activeShotContext = context
            pendingFrame = frame
            pendingContext = context
            if (inFlightJob == null) {
                jobToStart = maybePrepareLocked()
            }
        }
        jobsToCancel.forEach { it.cancel() }
        jobToStart?.start()
    }

    fun onContextChanged() {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(lock) {
            if (closed) return
            generation += 1
            inFlightJob?.let { jobsToCancel += it }
            inFlightJob = null
            throttleJob?.let { jobsToCancel += it }
            throttleJob = null
            pendingFrame = null
            pendingContext = null
            activeShotContext = null
            lastRequestStartedAtMs = null
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun close() {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(lock) {
            if (closed) return
            closed = true
            generation += 1
            inFlightJob?.let { jobsToCancel += it }
            inFlightJob = null
            throttleJob?.let { jobsToCancel += it }
            throttleJob = null
            pendingFrame = null
            pendingContext = null
            activeShotContext = null
            lastRequestStartedAtMs = null
        }
        jobsToCancel.forEach { it.cancel() }
    }

    /** Caller must hold [lock]. Returns a lazy job that must be started outside the lock. */
    private fun maybePrepareLocked(): Job? {
        if (closed) return null
        val frame = pendingFrame ?: return null
        val context = pendingContext ?: return null
        val now = clock()
        val lastStarted = lastRequestStartedAtMs
        if (lastStarted != null && minRequestIntervalMs > 0L && now - lastStarted < minRequestIntervalMs) {
            val waitMs = minRequestIntervalMs - (now - lastStarted)
            if (throttleJob == null) {
                val token = generation
                val timer = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    delay(waitMs)
                    onThrottleElapsed(token)
                }
                throttleJob = timer
                return timer
            }
            return null
        }
        throttleJob?.cancel()
        throttleJob = null
        pendingFrame = null
        pendingContext = null
        lastRequestStartedAtMs = now
        val token = generation
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            executeRequest(frame, context, token)
        }
        inFlightJob = job
        return job
    }

    private fun onThrottleElapsed(token: Long) {
        var jobToStart: Job? = null
        synchronized(lock) {
            if (closed || token != generation) return
            throttleJob = null
            jobToStart = maybePrepareLocked()
        }
        jobToStart?.start()
    }

    private suspend fun executeRequest(
        frame: LiveFrame,
        context: LiveShotContext,
        token: Long
    ) {
        val selfJob = currentCoroutineContext()[Job]
        val canStart = synchronized(lock) { !closed && token == generation }
        if (!canStart) {
            synchronized(lock) {
                if (inFlightJob === selfJob) inFlightJob = null
            }
            return
        }
        val providerId = provider.id
        sink.onLiveAnalysisStarted(context, providerId)
        val outcome: ProviderOutcome = try {
            val result = withTimeoutOrNull(requestTimeoutMs) {
                provider.analyze(LiveAnalysisRequest(frame.jpeg, context))
            }
            result ?: ProviderOutcome.Failure(
                AnalysisError(
                    code = AnalysisErrorCode.TIMEOUT,
                    message = "Analysis timed out after ${requestTimeoutMs}ms",
                    retryable = true
                )
            )
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (inFlightJob === selfJob) inFlightJob = null
            }
            throw e
        } catch (e: Exception) {
            ProviderOutcome.Failure(
                AnalysisError(
                    code = AnalysisErrorCode.UNKNOWN,
                    message = e.message ?: e::class.java.simpleName,
                    retryable = false
                )
            )
        }

        var deliver: (() -> Unit)? = null
        var nextJob: Job? = null
        synchronized(lock) {
            if (inFlightJob === selfJob) inFlightJob = null
            val stillCurrent = !closed && token == generation
            if (stillCurrent) {
                deliver = when (outcome) {
                    is ProviderOutcome.Success -> {
                        { sink.onLiveAnalysisSucceeded(context, outcome.analysis, providerId) }
                    }
                    is ProviderOutcome.Failure -> {
                        {
                            sink.onLiveAnalysisFailed(
                                context,
                                outcome.error.code.name,
                                outcome.error.message,
                                providerId
                            )
                        }
                    }
                }
                nextJob = maybePrepareLocked()
            }
        }
        deliver?.invoke()
        nextJob?.start()
    }
}
