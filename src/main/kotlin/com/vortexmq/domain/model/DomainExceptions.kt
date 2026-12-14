// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.domain.model

sealed class VortexDomainException(override val message: String) : RuntimeException(message)

class QueueAlreadyExistsException(queueName: String) :
    VortexDomainException("Queue '$queueName' already exists.")

class QueueNotFoundException(queueName: String) :
    VortexDomainException("Queue '$queueName' was not found.")

/**
 * Thrown when `(queueName, taskName)` collides with an active task or an unexpired Tombstone.
 * Mirrors GCP Cloud Tasks by returning HTTP 409 Conflict (ALREADY_EXISTS) for ingestion deduplication.
 */
class TaskAlreadyExistsException(queueName: String, taskName: String, expiresAtMs: Long) :
    VortexDomainException(
        "Deduplication triggered (Tombstone): task '$taskName' already exists in queue '$queueName' " +
            "(deduplication window active until epoch $expiresAtMs)."
    )

class TaskNotFoundException(queueName: String, taskName: String) :
    VortexDomainException("Task '$taskName' was not found in queue '$queueName'.")

class InvalidTaskStateException(taskName: String, currentState: TaskState, operation: String) :
    VortexDomainException("Operation '$operation' is invalid for task '$taskName' in state '$currentState'.")

class DomainValidationException(message: String) :
    VortexDomainException(message)
