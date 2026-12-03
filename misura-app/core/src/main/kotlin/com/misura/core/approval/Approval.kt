package com.misura.core.approval

import com.misura.core.task.Payload
import kotlinx.serialization.Serializable

const val APPROVAL_TTL_MS = 10 * 60 * 1000L

/**
 * What approved a send. A tap on the card, or (debug builds, owner decision 2 Dec) the owner's spoken "ok" on a headset conversation after
 * Misura read the message out in full, matched in code ([com.misura.core.voice.isVoiceOk]) and followed by a 10 s spoken undo.
 */
enum class ApprovalSource { BUTTON, VOICE }

/** Permission to commit exactly one payload once. */
@Serializable
data class Approval(
    val id: String,
    val taskId: String,
    val payloadDigest: String,
    val grantedAt: Long,
    val expiresAt: Long,
    val source: ApprovalSource,
    val consumedByAttempt: String? = null,
)

fun Approval.covers(taskId: String, payload: Payload, now: Long): Boolean =
    consumedByAttempt == null && this.taskId == taskId && now <= expiresAt && payloadDigest == payload.digest()
