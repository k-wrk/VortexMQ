package com.vortexmq.domain.model

sealed class VortexDomainException(override val message: String) : RuntimeException(message)

class QueueAlreadyExistsException(queueName: String) :
    VortexDomainException("A fila '$queueName' já existe.")

class QueueNotFoundException(queueName: String) :
    VortexDomainException("A fila '$queueName' não foi encontrada.")

/**
 * Lançada quando o par (queueName, taskName) colide com uma task ativa ou um Tombstone ainda válido.
 * No GCP Cloud Tasks, isso retorna HTTP 409 Conflict (ALREADY_EXISTS) para garantir deduplicação na ingestão.
 */
class TaskAlreadyExistsException(queueName: String, taskName: String, expiresAtMs: Long) :
    VortexDomainException(
        "Deduplicação acionada (Tombstone): a task '$taskName' já foi criada na fila '$queueName' " +
            "(janela de deduplicação ativa até epoch $expiresAtMs)."
    )

class TaskNotFoundException(queueName: String, taskName: String) :
    VortexDomainException("A task '$taskName' não foi encontrada na fila '$queueName'.")

class InvalidTaskStateException(taskName: String, currentState: TaskState, operation: String) :
    VortexDomainException("Operação '$operation' inválida para a task '$taskName' no estado atual '$currentState'.")

class DomainValidationException(message: String) :
    VortexDomainException(message)
