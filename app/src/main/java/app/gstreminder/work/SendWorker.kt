package app.gstreminder.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.gstreminder.data.Repository
import app.gstreminder.data.SendMode
import app.gstreminder.data.Settings
import app.gstreminder.data.SmsStatus
import app.gstreminder.repo
import app.gstreminder.sms.SmsSender
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Sends queued reminders one by one until the daily limit is reached or the queue is empty.
 * Whatever is left stays QUEUED and is picked up by tomorrow's automatic run.
 */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!running.tryLock()) return Result.success() // another batch is already sending
        try {
            return run()
        } finally {
            running.unlock()
        }
    }

    private suspend fun run(): Result {
        val ctx = applicationContext
        val repo = ctx.repo
        val settings = repo.settings
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val onlyId = inputData.getLong(KEY_DEALER_ID, -1)
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("hh:mm a"))
        val label = if (manual) "Manual" else "Auto"

        repo.expireStaleSending()

        if (!SmsSender.hasPermission(ctx)) {
            settings.lastRun = "$label $time: SMS permission not granted. Open the app and tap Send."
            settings.batchActive = false
            Notifier.alert(ctx, "Reminders not sent", "SMS permission is missing. Open GST Reminder and tap Send now.", problem = true)
            return Result.success()
        }
        val hour = LocalTime.now().hour
        if (!manual && (hour < settings.startHour || hour >= settings.endHour)) {
            settings.lastRun = "$label $time: outside sending hours (${settings.startHour}:00–${settings.endHour}:00), skipped."
            return Result.success()
        }
        val cycle = repo.cycles.active() ?: return Result.success()
        val needsSimLookup = settings.dualSim || settings.simSlot >= 0
        if (needsSimLookup && !SmsSender.hasPhonePermission(ctx)) {
            settings.lastRun = "$label $time: phone permission needed to choose the SIM card. Open the app and tap Send."
            settings.batchActive = false
            Notifier.alert(ctx, "Reminders not sent", "Phone permission is needed to pick the SIM card. Open GST Reminder and tap Send now.", problem = true)
            return Result.success()
        }
        val limitText = if (settings.dualSim) "daily limits of both SIMs reached" else "daily limit of ${settings.dailyLimit} reached"

        val startedAt = System.currentTimeMillis()
        val singleSend = onlyId >= 0
        // Foreground = a visible "Sending…" notification; the phone then lets the job run until done.
        // Starting it can be refused when the app is in the background (Android 12+): then fall back
        // to normal background work, which is cut off after ~10 minutes and continued in a new run.
        val foreground = !singleSend && runCatching { setForeground(Notifier.foregroundInfo(ctx, 0, null)) }.isSuccess
        if (!singleSend) {
            settings.batchActive = true
            settings.batchManual = manual
            settings.heartbeat = System.currentTimeMillis()
        }
        var sent = 0
        var failed = 0
        var stopReason: String? = null
        // A SIM that fails 3 times in a row is rested for this run; the other SIM carries on.
        val failuresInARow = HashMap<Int, Int>()
        val restedSlots = HashSet<Int>()
        var pauses = 0
        var lastBeat = 0L
        fun beat() {
            val t = System.currentTimeMillis()
            if (!singleSend && t - lastBeat > 15_000) { settings.heartbeat = t; lastBeat = t }
        }

        while (true) {
            val dealer = if (onlyId >= 0) {
                if (sent + failed > 0) break
                repo.dealers.get(onlyId)?.takeIf { it.phone != null && it.status != SmsStatus.SENDING }
            } else repo.dealers.nextQueued(cycle.id)
            if (dealer == null || dealer.phone == null) break

            val msg = repo.buildMessage(dealer)
            var slot = repo.pickSlot(msg.info.segments, restedSlots)
            if (slot == null && restedSlots.isNotEmpty() && repo.pickSlot(msg.info.segments) != null) {
                val notSending = restedSlots.sorted().joinToString(" and ") { SmsSender.slotLabel(ctx, settings.sendSlot(it)) }
                if (settings.slots.any { it !in restedSlots }) {
                    // The working SIM reached its limit; the other one isn't sending: don't keep retrying it.
                    stopReason = "the working SIM reached its daily limit, and $notSending is not sending SMS " +
                        "(check its SMS pack / balance)"
                    break
                }
                // Quota is left but every SIM keeps failing (operator throttling, no signal…):
                // pause and try again instead of giving up.
                if (singleSend || pauses >= MAX_PAUSES) {
                    stopReason = "SMS keep failing on ${if (settings.dualSim) "both SIMs" else "the SIM"}. " +
                        "Check signal, SIM balance and the operator's SMS limit, then tap Send now."
                    break
                }
                pauses++
                Notifier.alert(
                    ctx, "Sending paused for ${PAUSE_MS / 60000} minutes",
                    "SMS keep failing right now (sent $sent so far). Trying again automatically (pause $pauses/$MAX_PAUSES).",
                    problem = true,
                )
                val until = System.currentTimeMillis() + PAUSE_MS
                while (System.currentTimeMillis() < until) { beat(); delay(30_000) }
                restedSlots.clear()
                failuresInARow.clear()
                slot = repo.pickSlot(msg.info.segments)
            }
            if (slot == null) { stopReason = limitText; break }
            val subscriptionId = SmsSender.subscriptionForSlot(ctx, settings.sendSlot(slot))
            if (subscriptionId == null) { stopReason = "SIM ${slot + 1} not found. If you only have one SIM, set SIM ${slot + 1} limit to 0 in Settings."; break }

            val now = System.currentTimeMillis()
            repo.dealers.update(
                dealer.copy(
                    status = SmsStatus.SENDING, message = msg.text, segments = msg.info.segments,
                    attempts = dealer.attempts + 1, lastError = null, sentAt = now, deliveredAt = null, updatedAt = now,
                    simSlot = slot,
                )
            )
            repo.usage.add(repo.today(), slot, msg.info.segments)
            setProgress(workDataOf(KEY_SENT to sent, KEY_CURRENT to dealer.name))
            if (!singleSend) settings.heartbeat = System.currentTimeMillis()
            if (foreground) runCatching { setForeground(Notifier.foregroundInfo(ctx, sent, dealer.name)) }

            try {
                SmsSender.send(ctx, dealer.id, dealer.phone, msg.text, subscriptionId, token = now)
            } catch (e: Exception) {
                repo.usage.add(repo.today(), slot, -msg.info.segments)
                val d = repo.dealers.get(dealer.id)!!
                repo.dealers.update(d.copy(status = SmsStatus.FAILED, lastError = "Could not send: ${e.message}"))
                stopReason = "phone refused to send (${e.message})"
                failed++
                break
            }

            // Wait for the phone to confirm (or reject) this SMS before sending the next one.
            // With two SIMs, a SIM whose SMS just hang (e.g. no SMS pack) is given up on quickly and
            // the other SIM carries on; with one SIM we wait longer (an Android prompt may be open).
            val otherSimUsable = settings.dualSim && repo.pickSlot(1, restedSlots + slot) != null
            val outcome = awaitResult(
                repo, dealer.id, dealer.name,
                giveUpAfter = if (otherSimUsable) SIM_HANG_MS else LONG_WAIT_MS,
                warn = !otherSimUsable,
            ) { beat() }
            when {
                outcome == null && otherSimUsable -> {
                    restedSlots.add(slot)
                    Notifier.alert(
                        ctx, "${SmsSender.slotLabel(ctx, settings.sendSlot(slot))} is not sending SMS",
                        "An SMS on this SIM was not sent within ${SIM_HANG_MS / 1000} seconds – check its SMS pack / balance " +
                            "and signal. Continuing with the other SIM only. (Settings → SIM cards: set its limit to 0 to stop using it.)",
                        problem = true,
                    )
                }
                outcome == null -> {
                    stopReason = "the phone did not confirm the SMS to ${dealer.name} for ${LONG_WAIT_MS / 60000} minutes. " +
                        "Check for an Android prompt, then tap Send now."
                    break
                }
                outcome.status == SmsStatus.SENT || outcome.status == SmsStatus.DELIVERED -> {
                    sent++
                    failuresInARow[slot] = 0
                }
                else -> {
                    failed++
                    if (outcome.lastError?.startsWith(Repository.ERR_ANDROID_LIMIT) == true) {
                        stopReason = "Android asked for permission to send many SMS. Tap Allow (tick 'Always allow') and press Send again."
                        break
                    }
                    val inARow = (failuresInARow[slot] ?: 0) + 1
                    failuresInARow[slot] = inARow
                    if (inARow >= 3 && restedSlots.add(slot) && settings.dualSim) {
                        Notifier.alert(
                            ctx, "${SmsSender.slotLabel(ctx, settings.sendSlot(slot))} is not sending SMS",
                            "3 SMS in a row failed on this SIM (${outcome.lastError}). Check its SMS pack / balance and signal. " +
                                "Continuing with the other SIM only. (Settings → SIM cards: set its limit to 0 to stop using it.)",
                            problem = true,
                        )
                    }
                }
            }

            if (!foreground && System.currentTimeMillis() - startedAt > MAX_RUN_MS) {
                // WorkManager stops workers after ~10 minutes: continue in a fresh run.
                enqueueContinuation(ctx, manual)
                stopReason = "continuing…"
                break
            }
            delay(settings.gapSeconds * 1000L)
        }

        val queuedLeft = repo.dealers.forCycle(cycle.id).count { it.status == SmsStatus.QUEUED }
        val summary = buildString {
            append("$label $time: sent $sent")
            if (failed > 0) append(", failed $failed")
            if (stopReason != null) append(" – stopped: $stopReason")
            if (queuedLeft > 0 && stopReason?.startsWith("continuing") != true) append(". $queuedLeft queued for next run.")
        }
        if (sent + failed > 0 || stopReason != null) settings.lastRun = summary
        val continuing = stopReason?.startsWith("continuing") == true
        if (!singleSend && !continuing) {
            settings.batchActive = false
            settings.resumeCount = 0
            notifyEnd(ctx, sent, failed, stopReason, queuedLeft, limitText)
        }
        return Result.success()
    }

    /** Tell the user how the batch ended – especially when it stopped before the queue/limit was done. */
    private fun notifyEnd(ctx: Context, sent: Int, failed: Int, stopReason: String?, queuedLeft: Int, limitText: String) {
        val counts = "Sent $sent" + (if (failed > 0) ", failed $failed" else "") + "."
        when {
            sent + failed == 0 && stopReason == null -> {} // nothing was waiting
            stopReason == null && queuedLeft == 0 ->
                Notifier.alert(ctx, "All reminders sent", "$counts Nothing left in the queue.", problem = false)
            stopReason == null -> {} // nothing more could be sent right now (e.g. only single sends left)
            stopReason == limitText ->
                Notifier.alert(ctx, "Today's SMS limit reached", "$counts $queuedLeft queued – they go out tomorrow.", problem = false)
            else ->
                Notifier.alert(ctx, "Sending stopped", "$counts Reason: $stopReason $queuedLeft still queued. Open the app to send again.", problem = true)
        }
    }

    /**
     * Waits for the phone's sent/failed report. Slow confirmations are normal on some networks, so
     * after [RESULT_TIMEOUT_MS] the user is told (an Android prompt may be waiting) and we keep
     * waiting up to [LONG_WAIT_MS] before giving up.
     */
    private suspend fun awaitResult(
        repo: Repository,
        id: Long,
        name: String,
        giveUpAfter: Long,
        warn: Boolean,
        beat: () -> Unit,
    ): app.gstreminder.data.Dealer? {
        val started = System.currentTimeMillis()
        var warned = false
        while (System.currentTimeMillis() - started < giveUpAfter) {
            val d = repo.dealers.get(id) ?: return null
            if (d.status != SmsStatus.SENDING) return d
            if (warn && !warned && System.currentTimeMillis() - started > RESULT_TIMEOUT_MS) {
                warned = true
                Notifier.alert(
                    applicationContext, "Waiting for the phone",
                    "The SMS to $name is not confirmed yet. If Android shows a prompt about sending many messages, " +
                        "tick \"Always allow\" and tap Allow. Sending continues automatically.",
                    problem = true,
                )
            }
            beat()
            delay(500)
        }
        return null
    }

    companion object {
        const val KEY_MANUAL = "manual"
        const val KEY_DEALER_ID = "dealerId"
        const val KEY_SENT = "sent"
        const val KEY_CURRENT = "current"
        private const val MAX_RUN_MS = 8 * 60 * 1000L
        private const val RESULT_TIMEOUT_MS = 45 * 1000L
        private const val LONG_WAIT_MS = 10 * 60 * 1000L
        /** Dual SIM: an SMS not confirmed within this time marks its SIM as not working for this run. */
        private const val SIM_HANG_MS = 90 * 1000L
        private const val PAUSE_MS = 5 * 60 * 1000L
        private const val MAX_PAUSES = 2
        private val running = Mutex()

        const val WORK_SEND = "send"
        const val WORK_CONTINUE = "send-continue"
        const val WORK_DAILY = "daily"

        private fun enqueueContinuation(context: Context, manual: Boolean) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_CONTINUE, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SendWorker>()
                    .setInitialDelay(5, TimeUnit.SECONDS)
                    .setInputData(workDataOf(KEY_MANUAL to manual))
                    .build(),
            )
        }
    }
}

object Scheduler {
    fun sendNow(context: Context, dealerId: Long = -1) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            if (dealerId >= 0) "send-one-$dealerId" else SendWorker.WORK_SEND,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SendWorker>()
                .setInputData(workDataOf(SendWorker.KEY_MANUAL to true, SendWorker.KEY_DEALER_ID to dealerId))
                .build(),
        )
    }

    /** Restart an interrupted batch, replacing any stuck run. */
    fun resume(context: Context, manual: Boolean) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            SendWorker.WORK_SEND, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SendWorker>().setInputData(workDataOf(SendWorker.KEY_MANUAL to manual)).build(),
        )
    }

    fun stop(context: Context) {
        context.repo.settings.batchActive = false // stopped on purpose: the watchdog must not restart it
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(SendWorker.WORK_SEND)
        wm.cancelUniqueWork(SendWorker.WORK_CONTINUE)
    }

    /** Runs a batch every day at the configured time. [replace] = settings changed. */
    fun scheduleDaily(context: Context, settings: Settings, replace: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!settings.autoSend || settings.sendMode != SendMode.AUTO) {
            wm.cancelUniqueWork(SendWorker.WORK_DAILY)
            return
        }
        val now = LocalDateTime.now()
        var next = now.toLocalDate().atTime(settings.sendAtMinutes / 60, settings.sendAtMinutes % 60)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val request = PeriodicWorkRequestBuilder<SendWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(Duration.between(now, next).toMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().build())
            .setInputData(workDataOf(SendWorker.KEY_MANUAL to false))
            .build()
        wm.enqueueUniquePeriodicWork(
            SendWorker.WORK_DAILY,
            if (replace) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun nextAutoRunText(settings: Settings): String {
        if (settings.sendMode != SendMode.AUTO) return "One-tap mode: tap Start sending each day"
        if (!settings.autoSend) return "Auto-send is off"
        val now = LocalDateTime.now()
        val at = LocalTime.of(settings.sendAtMinutes / 60, settings.sendAtMinutes % 60)
        val day = if (now.toLocalTime().isBefore(at)) "today" else "tomorrow"
        return "Next auto-send: $day ${at.format(DateTimeFormatter.ofPattern("hh:mm a"))}"
    }
}

/**
 * Restarts a batch the phone killed in the background (stale heartbeat), and tells the user.
 * Runs every 15 minutes and whenever the app is opened.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Watchdog.check(applicationContext)
        return Result.success()
    }
}

object Watchdog {
    /** No heartbeat for this long while a batch is active = the sending job was killed. */
    private const val STALE_MS = 4 * 60 * 1000L
    private const val MAX_RESUMES = 3
    private const val WORK_WATCHDOG = "watchdog"

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_WATCHDOG, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build(),
        )
    }

    fun check(context: Context) {
        val s = context.repo.settings
        if (!s.batchActive || System.currentTimeMillis() - s.heartbeat < STALE_MS) return
        if (s.resumeCount >= MAX_RESUMES) {
            s.batchActive = false
            s.resumeCount = 0
            s.lastRun = "Sending kept stopping in the background – allow background running in Settings, then tap Send now."
            Notifier.alert(
                context, "Sending keeps stopping",
                "Your phone keeps stopping GST Reminder in the background. Open the app → Settings → Background sending → Allow, " +
                    "then tap Send now.",
                problem = true,
            )
            return
        }
        s.resumeCount = s.resumeCount + 1
        s.heartbeat = System.currentTimeMillis() // don't restart twice
        Scheduler.resume(context, s.batchManual)
        Notifier.alert(
            context, "Sending was interrupted",
            "The phone stopped sending in the background. Restarted automatically (${s.resumeCount}/$MAX_RESUMES).",
            problem = true,
        )
    }
}
