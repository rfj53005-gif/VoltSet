package io.voltset.sm8850

import android.content.Context
import io.voltset.sm8850.core.CpuCoreStatus
import io.voltset.sm8850.core.QptInstantPower
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.QptRawSample
import io.voltset.sm8850.core.QptSessionStats
import io.voltset.sm8850.core.QptSessionTracker
import io.voltset.sm8850.core.VoltageDiffRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class TelemetryClient {
    IN_APP,
    OVERLAY,
}

internal data class LiveTelemetryState(
    val running: Boolean = false,
    val inAppActive: Boolean = false,
    val overlayActive: Boolean = false,
    val liveRaw: QptRawSample? = null,
    val instant: QptInstantPower? = null,
    val session: QptSessionStats? = null,
    val history: List<QptInstantPower> = emptyList(),
    val error: String? = null,
) {
    // Frequency, PMIC and load come from the latest frame, never from an older power interval.
    private val activeRaw get() = liveRaw.takeIf { running }
    val activeVoltages get() = activeRaw?.voltages
    val activeCpu0FreqKhz get() = activeRaw?.cpu0FreqKhz ?: 0
    val activeCpu1FreqKhz get() = activeRaw?.cpu1FreqKhz ?: 0
    val activeGpuFreqHz get() = activeRaw?.gpuFreqHz ?: 0L
    val activeTempC get() = activeRaw?.cpuTempC
    val activeCoreStatuses: List<CpuCoreStatus> get() = activeRaw?.coreStatuses.orEmpty()

    fun sampled(
        sample: QptRawSample,
        delta: QptInstantPower?,
        stats: QptSessionStats?,
        recent: List<QptInstantPower>,
        frozen: Boolean,
    ): LiveTelemetryState = copy(
        liveRaw = sample,
        instant = delta,
        session = stats,
        history = recent,
        error = if (frozen) "QPT 硬件计数器未增长" else null,
    )

    fun stopped(reason: String? = null): LiveTelemetryState = copy(
        running = false, inAppActive = false, overlayActive = false,
        liveRaw = null, instant = null, error = reason,
    )
}

/**
 * Process-wide singleton coordinating a single `vsetqpt` sampler stream across both
 * the in-app Voltage screen and the optional floating overlay service (avoiding `flock` contention).
 */
internal object LiveTelemetryHub {
    private const val MAX_SESSION_SAMPLES = 600
    private const val MAX_HISTORY_POINTS = 60

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()
    private val activeClients = linkedSetOf<TelemetryClient>()
    private val tracker = QptSessionTracker(maxSamples = MAX_SESSION_SAMPLES)

    private var backend: RootBackend? = null
    private var streamJob: Job? = null
    private var lastRawSample: QptRawSample? = null
    private var stressTracker: QptSessionTracker? = null

    @Volatile
    var scmiRows: List<VoltageDiffRow> = emptyList()

    private val _state = MutableStateFlow(LiveTelemetryState())
    val state: StateFlow<LiveTelemetryState> = _state.asStateFlow()

    fun acquire(context: Context, client: TelemetryClient) {
        val startNew: Boolean
        val previousJob: Job?
        synchronized(lock) {
            if (backend == null) {
                backend = RootBackend(context.applicationContext)
            }
            val wasEmpty = activeClients.isEmpty()
            activeClients.add(client)
            startNew = wasEmpty || streamJob?.isActive != true
            previousJob = if (startNew) streamJob else null
            if (startNew) {
                lastRawSample = null
                tracker.clear()
            }
        }
        _state.update {
            if (startNew) {
                LiveTelemetryState(
                    running = true,
                    inAppActive = TelemetryClient.IN_APP in activeClients,
                    overlayActive = TelemetryClient.OVERLAY in activeClients,
                )
            } else {
                it.copy(
                    inAppActive = TelemetryClient.IN_APP in activeClients,
                    overlayActive = TelemetryClient.OVERLAY in activeClients,
                )
            }
        }
        if (startNew) {
            launchStream(previousJob)
        }
    }

    fun release(client: TelemetryClient) {
        val jobToCancel: Job?
        val inApp: Boolean
        val overlay: Boolean
        synchronized(lock) {
            activeClients.remove(client)
            inApp = TelemetryClient.IN_APP in activeClients
            overlay = TelemetryClient.OVERLAY in activeClients
            jobToCancel = if (activeClients.isEmpty()) streamJob else null
        }
        jobToCancel?.cancel()
        _state.update {
            if (inApp || overlay) it.copy(inAppActive = inApp, overlayActive = overlay)
            else if (it.running) it.stopped() else it
        }
    }

    fun resetSession() {
        synchronized(lock) {
            lastRawSample = null
            tracker.clear()
        }
        _state.update {
            it.copy(
                liveRaw = null,
                instant = null,
                session = null,
                history = emptyList(),
                error = null,
            )
        }
    }

    fun attachStressTracker(newTracker: QptSessionTracker?) {
        synchronized(lock) {
            stressTracker = newTracker
        }
    }

    fun detachStressTracker(expected: QptSessionTracker) {
        synchronized(lock) {
            if (stressTracker === expected) {
                stressTracker = null
            }
        }
    }

    fun snapshotStressTracker(expected: QptSessionTracker): QptSessionStats? =
        synchronized(lock) { expected.snapshot() }

    private fun launchStream(previousJob: Job?) {
        val activeBackend = synchronized(lock) { backend } ?: return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) { previousJob?.join() }
            ensureActive()
            try {
                activeBackend.streamPowerSamples().collect { sample ->
                    val delta: QptInstantPower?
                    val session: QptSessionStats?
                    val history: List<QptInstantPower>
                    val frozen: Boolean
                    synchronized(lock) {
                        val previous = lastRawSample
                        lastRawSample = sample
                        delta = previous?.let { QptPowerParser.computeDelta(it, sample) }
                        if (delta != null) {
                            session = tracker.add(delta)
                            stressTracker?.add(delta)
                            frozen = tracker.isFrozen && sample.energyUjByRail.isNotEmpty()
                            history = tracker.recentHistory(MAX_HISTORY_POINTS)
                        } else {
                            session = tracker.snapshot()
                            frozen = false
                            history = tracker.recentHistory(MAX_HISTORY_POINTS)
                        }
                    }
                    _state.update { current ->
                        if (current.running) current.sampled(sample, delta, session, history, frozen) else current
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                val shouldClearClients: Boolean
                synchronized(lock) {
                    shouldClearClients = streamJob === coroutineContext[Job]
                    if (shouldClearClients) {
                        activeClients.clear()
                    }
                }
                if (shouldClearClients) {
                    _state.update {
                        it.stopped(err.message ?: "读取硬件电压/功耗失败")
                    }
                }
            }
        }
        synchronized(lock) {
            streamJob = job
        }
        job.start()
    }
}
