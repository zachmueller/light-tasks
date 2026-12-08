package com.zachmueller.tasks

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/*
 * Pure, Android-free offline queue logic (unit-tested in OfflineQueueTest). Persistence, the
 * process-wide flush lock and the background job live in OfflineSync.
 */

/**
 * Something done on the phone that Todoist hasn't been told yet. Adds, edits, reschedules and completes
 * always go through this queue, online or not: online, the queue empties within a second or so.
 */
@Serializable
sealed class PendingAction {
    /** Local id; also sent as `X-Request-Id`, so Todoist can drop a retried duplicate. */
    abstract val id: String
    abstract val createdAtMillis: Long

    /** Whether the next flush should send this (a rejected add waits for RETRY or REMOVE). */
    abstract val sendable: Boolean

    /** Not to be sent yet at [now], though [sendable]: a completion still in its undo window. */
    open fun heldAt(now: Long): Boolean = false

    /** A reschedule or an edit: the task shows changed until a fetch has the change. */
    val changesTask: Boolean get() = this is Reschedule || this is Edit

    /**
     * A quick add of [text] as typed (Todoist reads dates etc. out of it when it syncs), with the
     * form's picks in [draft] applied on top (see [sendAdd]).
     */
    @Serializable
    @SerialName("add")
    data class Add(
        override val id: String,
        val text: String,
        override val createdAtMillis: Long,
        /** Why Todoist turned it down for good; null while it's still waiting to send. */
        val failure: String? = null,
        /** Null for adds queued before the add form existed: a plain quick add. */
        val draft: TaskDraft? = null,
        /** Set once Todoist has created the task, while the picks are still being applied. */
        val progress: AddProgress? = null,
    ) : PendingAction() {
        override val sendable get() = failure == null
    }

    /**
     * A new due date ([due]; null = no date) worked out from [task], the snapshot it was
     * rescheduled from (see [rescheduledDue]). Shown at its new date straight away.
     */
    @Serializable
    @SerialName("reschedule")
    data class Reschedule(
        override val id: String,
        val task: TodoistTask,
        val due: TodoistDue?,
        override val createdAtMillis: Long,
    ) : PendingAction() {
        override val sendable get() = true
    }

    /**
     * The Edit task form's changes ([edit]) to [task], the snapshot they were made on. Shown
     * straight away (see [withEdit]); sent as one Sync request (see [editCommands]).
     */
    @Serializable
    @SerialName("edit")
    data class Edit(
        override val id: String,
        val task: TodoistTask,
        val edit: TaskEdit,
        override val createdAtMillis: Long,
    ) : PendingAction() {
        override val sendable get() = true
    }

    /**
     * A completion; [task] is the snapshot it was completed from. One from a row's circle is held
     * until [holdUntilMillis] (its undo window, [COMPLETE_UNDO_WINDOW]); one from the detail
     * screen's COMPLETE goes straight away (null).
     */
    @Serializable
    @SerialName("complete")
    data class Complete(
        override val id: String,
        val task: TodoistTask,
        override val createdAtMillis: Long,
        val holdUntilMillis: Long? = null,
    ) : PendingAction() {
        override val sendable get() = true

        override fun heldAt(now: Long) = holdUntilMillis?.let { now < it } == true
    }
}

/** How long a completion from a row's circle waits before it's sent: tapping the circle again takes it back. */
val COMPLETE_UNDO_WINDOW = 2.5.seconds

/** When the last undo window among [actions] ends, if one is still open at [now]; else null. */
fun holdEndsAt(actions: List<PendingAction>, now: Long): Long? =
    actions.filter { it.sendable && it.heldAt(now) }
        .mapNotNull { (it as? PendingAction.Complete)?.holdUntilMillis }
        .maxOrNull()

/** How a failed send is handled. */
enum class SendFailure {
    /** No network, a timeout, rate limiting or a Todoist outage: keep it and try again later. */
    Transient,

    /** The token was rejected: stop, and send everything once a new token is entered. */
    TokenRejected,

    /** Todoist refused this action itself (a 4xx): retrying won't help. */
    Rejected,
}

fun classifySendFailure(error: Throwable): SendFailure = when {
    error is InvalidTokenException -> SendFailure.TokenRejected
    error is TodoistHttpException && error.status in 400..499 && error.status != 408 && error.status != 429 ->
        SendFailure.Rejected
    else -> SendFailure.Transient
}

/** What a flush got through before it finished or stopped. */
data class FlushResult(
    /** Sent and accepted (including completes of tasks that no longer exist). */
    val sent: List<PendingAction>,
    /** Turned down for good: failed adds are kept and marked, edits, reschedules and completes are dropped. */
    val rejected: List<PendingAction>,
    /** Why it stopped early, with sendable actions left: [SendFailure.Transient] or [SendFailure.TokenRejected]. */
    val stoppedBy: SendFailure? = null,
)

/**
 * Sends the queue oldest first, one action at a time. [load] is re-read before each send, so an
 * action removed meanwhile (REMOVE, UNDO) isn't sent. Actions held at [now] (a completion in its
 * undo window) are skipped: a later flush sends them. [onSent] / [onRejected] must take the
 * action out of the sendable queue; each action is tried at most once per flush regardless.
 *
 * Stops at the first transient failure (later actions would very likely fail the same way, and
 * order is kept) or a rejected token.
 *
 * Sending an action and recording the outcome can't be cancelled halfway (a replaced background
 * job, a token change): an action Todoist accepted always leaves the queue, so it's never resent.
 * Cancellation takes effect between actions.
 */
suspend fun flushPendingActions(
    load: suspend () -> List<PendingAction>,
    send: suspend (PendingAction) -> Result<Unit>,
    onSent: suspend (PendingAction) -> Unit,
    onRejected: suspend (PendingAction, Throwable) -> Unit,
    now: () -> Long = System::currentTimeMillis,
): FlushResult {
    val tried = mutableSetOf<String>()
    val sent = mutableListOf<PendingAction>()
    val rejected = mutableListOf<PendingAction>()
    while (true) {
        val next = load().firstOrNull { it.sendable && !it.heldAt(now()) && it.id !in tried } ?: break
        tried += next.id
        val stop = withContext(NonCancellable) {
            val error = send(next).exceptionOrNull()
            if (error == null) {
                onSent(next)
                sent += next
                return@withContext null
            }
            when (val kind = classifySendFailure(error)) {
                SendFailure.Rejected -> {
                    onRejected(next, error)
                    rejected += next
                    null
                }
                else -> kind
            }
        }
        if (stop != null) return FlushResult(sent, rejected, stoppedBy = stop)
    }
    return FlushResult(sent, rejected)
}

/**
 * The short reason shown on a failed add. [created]: the task is in Todoist already, and only
 * applying the picks (project, due, labels…) was refused.
 */
fun rejectionMessage(error: Throwable, created: Boolean = false): String {
    val code = if (error is TodoistHttpException) " (error ${error.status})" else ""
    return if (created) {
        "Added to Todoist, but it refused the project, due date, assignee or labels$code. REMOVE keeps the task as Todoist has it."
    } else {
        "Todoist couldn't add this$code."
    }
}

internal const val NOT_SYNCED_HEADER = "Not synced"

/** Label in front of a rejected add's row, where a time would go. */
internal const val FAILED_LABEL = "Failed"

/** The NOT SYNCED section: queued adds as typed, oldest first; null when there are none. */
fun buildNotSyncedSection(pending: List<PendingAction>): UpcomingSection? {
    val adds = pending.filterIsInstance<PendingAction.Add>()
    if (adds.isEmpty()) return null
    val rows = adds.sortedBy { it.createdAtMillis }.map { add ->
        UpcomingRow(
            content = readableText(add.text),
            timeLabel = if (add.failure != null) FAILED_LABEL else null,
            isRecurring = false,
            task = TodoistTask(id = add.id, content = add.text),
            pendingAdd = add,
        )
    }
    return UpcomingSection(header = NOT_SYNCED_HEADER, rows = rows)
}

/** Marks the rows of tasks completed here but not yet synced (shown struck through). */
fun markPendingCompletions(sections: List<UpcomingSection>, pending: List<PendingAction>): List<UpcomingSection> {
    val completing = pending.filterIsInstance<PendingAction.Complete>().map { it.task.id }.toSet()
    if (completing.isEmpty()) return sections
    return sections.map { section ->
        section.copy(rows = section.rows.map { row -> if (row.task.id in completing) row.copy(completionPending = true) else row })
    }
}

/** The home screen's title ("Today" / "Upcoming"): offline beats a pending count, which beats the refreshing ellipsis. */
fun homeTitle(view: HomeView, offline: Boolean, toSync: Int, refreshing: Boolean): String = when {
    offline -> "${view.label} (offline)"
    toSync > 0 -> "${view.label} · $toSync to sync"
    refreshing -> "${view.label}…"
    else -> view.label
}
