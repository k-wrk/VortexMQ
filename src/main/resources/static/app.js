const state = {
    activeView: "view-control-plane",
    queues: [],
    selectedQueueName: null,
    selectedFilterState: "",
    isEditingQueue: false,
    tasks: [],
    tombstones: [],
    workerLogs: [],
    sseEvents: [],
    globalMetrics: null,
    recentAttempts: [],
    prometheusText: ""
};

function defaultMockWorkerUrl(query = "") {
    return `${window.location.origin}/api/v1/mock-worker${query}`;
}

function defaultMockDlqUrl() {
    return `${window.location.origin}/api/v1/mock-dlq-webhook`;
}

function showToast(message, isError = false) {
    const container = document.getElementById("toast-container");
    const el = document.createElement("div");
    el.className = `toast ${isError ? "error" : ""}`;
    el.textContent = message;
    container.appendChild(el);
    setTimeout(() => el.remove(), 4400);
}

async function apiFetch(path, options = {}) {
    const res = await fetch(path, {
        headers: { "Content-Type": "application/json", ...(options.headers || {}) },
        ...options
    });
    const text = await res.text();
    const data = text ? JSON.parse(text) : null;
    if (!res.ok) {
        const msg = (data && data.message) ? `[HTTP ${res.status}] ${data.message}` : `Erro HTTP ${res.status}`;
        throw new Error(msg);
    }
    return data;
}

function formatDurationMs(ms) {
    if (ms === null || ms === undefined) return "—";
    if (ms < 1000) return `${ms}ms`;
    if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
    return `${(ms / 60000).toFixed(1)}m`;
}

function formatRelativeTime(targetMs) {
    if (!targetMs) return "—";
    const diff = targetMs - Date.now();
    const timeStr = new Date(targetMs).toLocaleTimeString("pt-BR", { hour12: false });
    if (Math.abs(diff) < 800) return `agora (${timeStr})`;
    if (diff > 0) return `em ${formatDurationMs(diff)} (${timeStr})`;
    return `há ${formatDurationMs(-diff)} (${timeStr})`;
}

function shortTraceId(traceparent) {
    if (!traceparent) return "—";
    const parts = traceparent.split("-");
    if (parts.length >= 2 && parts[1].length >= 12) {
        return parts[1].substring(0, 12) + "…";
    }
    return traceparent.substring(0, 14);
}

function formatPriorityBadge(priority) {
    if (priority >= 20) return `<span class="badge badge-dead_letter">CRITICAL (${priority})</span>`;
    if (priority >= 10) return `<span class="badge badge-paused">HIGH (${priority})</span>`;
    if (priority < 0) return `<span class="badge badge-canceled">LOW (${priority})</span>`;
    return `<span class="badge badge-dispatching">NORMAL (${priority})</span>`;
}

async function loadAllData() {
    try {
        const queues = await apiFetch("/api/v1/queues");
        state.queues = queues;
        document.getElementById("total-queues-badge").textContent = String(queues.length);

        if (!state.selectedQueueName && queues.length > 0) {
            state.selectedQueueName = queues[0].queue.name;
        } else if (state.selectedQueueName && !queues.some(q => q.queue.name === state.selectedQueueName)) {
            state.selectedQueueName = queues.length > 0 ? queues[0].queue.name : null;
        }

        renderSidebarQueues();
        renderActiveQueueSummary();

        if (state.selectedQueueName) {
            if (state.selectedFilterState === "TOMBSTONES") {
                const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(state.selectedQueueName)}/tombstones`);
                state.tombstones = res.tombstones || [];
                renderTombstonesTable();
            } else {
                const query = state.selectedFilterState ? `?state=${encodeURIComponent(state.selectedFilterState)}` : "";
                state.tasks = await apiFetch(`/api/v1/queues/${encodeURIComponent(state.selectedQueueName)}/tasks${query}`);
                renderTasksTable();
            }
        }

        state.workerLogs = await apiFetch("/api/v1/mock-worker/logs");
        renderWorkerFeed();

        if (state.activeView === "view-architecture-pipeline") {
            renderPipelineTopology();
        } else if (state.activeView === "view-observability") {
            await loadObservabilityViewData();
        }
    } catch (err) {
        console.error("Erro ao carregar dados:", err);
    }
}

async function loadObservabilityViewData() {
    try {
        const [metricsJson, recentAttempts, promRes] = await Promise.all([
            apiFetch("/api/v1/metrics"),
            apiFetch("/api/v1/attempts/recent?limit=25"),
            fetch("/metrics").then(r => r.text())
        ]);
        state.globalMetrics = metricsJson;
        state.recentAttempts = recentAttempts;
        state.prometheusText = promRes;
        renderObservabilityView();
    } catch (err) {
        console.error("Erro ao carregar observabilidade:", err);
    }
}

function renderSidebarQueues() {
    const container = document.getElementById("queue-list-container");
    if (state.queues.length === 0) {
        container.innerHTML = `<div class="empty-state">Nenhuma fila criada.</div>`;
        return;
    }

    container.innerHTML = state.queues.map(item => {
        const q = item.queue;
        const s = item.stats;
        const isActive = q.name === state.selectedQueueName;
        const badgeClass = q.state === "RUNNING" ? "badge-running" : "badge-paused";
        const cbState = (s.circuitBreaker && s.circuitBreaker.state) || "CLOSED";
        const cbBadge = cbState === "OPEN"
            ? `<span class="badge badge-dead_letter">CB:OPEN</span>`
            : (cbState === "HALF_OPEN" ? `<span class="badge badge-paused">CB:HALF</span>` : "");

        return `
            <div class="queue-item ${isActive ? "active" : ""}" data-queue-name="${q.name}">
                <div class="queue-item-header">
                    <span class="queue-item-name">${q.name}</span>
                    <span>${cbBadge} <span class="badge ${badgeClass}">${q.state}</span></span>
                </div>
                <div class="queue-item-metrics">
                    <div class="mini-stat">
                        <span class="mini-stat-label">SCHED</span>
                        <span class="mini-stat-val">${s.scheduledCount}</span>
                    </div>
                    <div class="mini-stat">
                        <span class="mini-stat-label">VOANDO</span>
                        <span class="mini-stat-val">${s.inFlightCount}</span>
                    </div>
                    <div class="mini-stat">
                        <span class="mini-stat-label">OK</span>
                        <span class="mini-stat-val">${s.succeededCount}</span>
                    </div>
                    <div class="mini-stat">
                        <span class="mini-stat-label">DLQ</span>
                        <span class="mini-stat-val">${s.deadLetterCount}</span>
                    </div>
                </div>
            </div>
        `;
    }).join("");

    container.querySelectorAll(".queue-item").forEach(el => {
        el.addEventListener("click", () => {
            state.selectedQueueName = el.getAttribute("data-queue-name");
            syncSimulatorInputsWithActiveQueue();
            loadAllData();
        });
    });
}

function getActiveQueueItem() {
    return state.queues.find(q => q.queue.name === state.selectedQueueName) || null;
}

function renderActiveQueueSummary() {
    const active = getActiveQueueItem();
    if (!active) return;

    const { queue, stats, backoffSchedulePreview, activeTombstonesCount } = active;
    const cb = stats.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 5 };

    document.getElementById("selected-queue-title").textContent = queue.name;
    const stateBadge = document.getElementById("selected-queue-state-badge");
    stateBadge.textContent = queue.state;
    stateBadge.className = `badge ${queue.state === "RUNNING" ? "badge-running" : "badge-paused"}`;

    const cbBadge = document.getElementById("selected-queue-cb-badge");
    cbBadge.textContent = `CB: ${cb.state}`;
    cbBadge.className = `badge ${
        cb.state === "CLOSED" ? "badge-succeeded" : (cb.state === "HALF_OPEN" ? "badge-paused" : "badge-dead_letter")
    }`;

    const hmacBadge = document.getElementById("selected-queue-hmac-badge");
    const hasHmac = queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret;
    hmacBadge.textContent = hasHmac ? "HMAC-SHA256 ATIVO" : "SEM HMAC";
    hmacBadge.className = `badge ${hasHmac ? "badge-dispatching" : "badge-canceled"}`;

    const pauseBtn = document.getElementById("btn-toggle-pause-queue");
    pauseBtn.textContent = queue.state === "RUNNING" ? "Pausar Fila (:pause)" : "Retomar Fila (:resume)";

    // Token Bucket Meter
    document.getElementById("metric-rate-val").textContent = `${queue.rateLimits.maxDispatchesPerSecond} /s`;
    document.getElementById("metric-tokens-sub").textContent =
        `Tokens prontos: ${stats.availableTokens.toFixed(1)} / ${queue.rateLimits.maxBurstSize}`;
    const tokenPct = Math.min(100, Math.round((stats.availableTokens / queue.rateLimits.maxBurstSize) * 100));
    document.getElementById("meter-token-bucket").style.width = `${tokenPct}%`;

    // Concurrency Meter (Little's Law)
    document.getElementById("metric-inflight-val").textContent =
        `${stats.inFlightCount} / ${queue.rateLimits.maxConcurrentDispatches}`;
    document.getElementById("metric-concurrency-sub").textContent =
        `DISPATCHING no DB: ${stats.dispatchingCount}`;
    const concPct = Math.min(100, Math.round((stats.inFlightCount / queue.rateLimits.maxConcurrentDispatches) * 100));
    document.getElementById("meter-concurrency").style.width = `${concPct}%`;

    // Circuit Breaker Metric Box
    document.getElementById("metric-cb-state-val").textContent = cb.state;
    if (cb.state === "OPEN" && cb.openUntilMs) {
        document.getElementById("metric-cb-failures-sub").textContent =
            `Reabre p/ HALF_OPEN ${formatRelativeTime(cb.openUntilMs)}`;
    } else {
        document.getElementById("metric-cb-failures-sub").textContent =
            `Falhas seguidas: ${cb.consecutiveFailures} / ${cb.failureThreshold}`;
    }

    // Counts
    document.getElementById("metric-scheduled-val").textContent = String(stats.scheduledCount);
    document.getElementById("metric-next-eta-sub").textContent =
        stats.nextScheduledAtMs ? `Próxima: ${formatRelativeTime(stats.nextScheduledAtMs)}` : "Fila sem espera";

    document.getElementById("metric-succeeded-val").textContent = String(stats.succeededCount);
    document.getElementById("metric-tombstones-sub").textContent =
        `Tombstones ativas: ${activeTombstonesCount} (TTL ${formatDurationMs(queue.tombstoneTtlMs)})`;

    document.getElementById("metric-dlq-val").textContent = String(stats.deadLetterCount);
    document.getElementById("metric-retry-sub").textContent =
        `maxAttempts: ${queue.retryConfig.maxAttempts === -1 ? "∞" : queue.retryConfig.maxAttempts} | maxDoublings: ${queue.retryConfig.maxDoublings}`;

    renderBackoffCurve(queue, backoffSchedulePreview, "backoff-curve-container");
}

function renderBackoffCurve(queue, steps, containerId) {
    const container = document.getElementById(containerId);
    if (!container) return;
    const rc = queue.retryConfig;
    const summaryEl = document.getElementById("backoff-formula-summary");
    if (summaryEl && containerId === "backoff-curve-container") {
        summaryEl.textContent =
            `minBackoff=${formatDurationMs(rc.minBackoffMs)} • maxBackoff=${formatDurationMs(rc.maxBackoffMs)} • maxDoublings=${rc.maxDoublings} • maxAttempts=${rc.maxAttempts}`;
    }

    if (!steps || steps.length === 0) {
        container.innerHTML = `<div class="empty-state">Sem retentativas configuradas (maxAttempts = 1).</div>`;
        return;
    }

    const maxDelay = Math.max(...steps.map(s => s.baseDelayMs), 1);

    container.innerHTML = steps.map(step => {
        const heightPx = Math.max(8, Math.round((step.baseDelayMs / maxDelay) * 56));
        const isLinear = step.phase === "LINEAR";
        return `
            <div class="backoff-step" title="Tentativa #${step.attemptNumber} (${step.phase}): aguarda +${formatDurationMs(step.baseDelayMs)}">
                <span class="backoff-delay">+${formatDurationMs(step.baseDelayMs)}</span>
                <div class="backoff-bar-wrap">
                    <div class="backoff-bar ${isLinear ? "linear" : ""}" style="height: ${heightPx}px"></div>
                </div>
                <span class="backoff-meta">#${step.attemptNumber} ${isLinear ? "LIN" : "EXP"}</span>
            </div>
        `;
    }).join("");
}

function renderPipelineTopology() {
    const active = getActiveQueueItem();
    const container = document.getElementById("pipeline-stages-container");
    if (!active || !container) return;

    const { queue, stats, activeTombstonesCount } = active;
    const cb = stats.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 5 };
    const hasHmac = Boolean(queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret);
    const nonRetryable = (queue.retryConfig.nonRetryableStatusCodes || []).join(", ") || "Nenhum (Padrão GCP)";

    container.innerHTML = `
        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 1 • ADR-002</span>
                <span class="badge badge-paused">Tombstone Gate</span>
            </div>
            <div class="stage-node-title">Ingestão &amp; Barreira de Deduplicação</div>
            <div class="stage-node-desc">
                Valida schema, normaliza ou gera o <code>traceparent</code> W3C e verifica colisão na tabela <code>task_tombstones</code> antes de aceitar a task.
            </div>
            <div class="stage-node-stats">
                <div>Tombstones Ativas: <strong>${activeTombstonesCount}</strong></div>
                <div>Janela TTL: <strong>${formatDurationMs(queue.tombstoneTtlMs)}</strong></div>
            </div>
        </div>

        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 2 • ADR-004 &amp; 006</span>
                <span class="badge badge-scheduled">SQLite WAL</span>
            </div>
            <div class="stage-node-title">Fila Persistente &amp; Prioridade</div>
            <div class="stage-node-desc">
                Tasks aguardam <code>scheduleTimeMs &lt;= now</code>. Quando há contenção, tasks vencidas são ordenadas por <code>priority DESC, scheduleTimeMs ASC</code>.
            </div>
            <div class="stage-node-stats">
                <div>Aguardando (SCHEDULED): <strong>${stats.scheduledCount}</strong></div>
                <div>Próximo ETA: <strong>${stats.nextScheduledAtMs ? formatRelativeTime(stats.nextScheduledAtMs) : "Imediato"}</strong></div>
            </div>
        </div>

        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 3 • ADR-003</span>
                <span class="badge ${cb.state === "CLOSED" ? "badge-succeeded" : "badge-dead_letter"}">${cb.state}</span>
            </div>
            <div class="stage-node-title">Circuit Breaker da Fila</div>
            <div class="stage-node-desc">
                Protege o backlog contra quedas sistêmicas do worker. Em <code>HALF_OPEN</code>, libera apenas 1 task de sonda (probe) para testar a saúde.
            </div>
            <div class="stage-node-stats">
                <div>Falhas Consecutivas: <strong>${cb.consecutiveFailures} / ${cb.failureThreshold}</strong></div>
                <div>Cooldown OPEN: <strong>${formatDurationMs(queue.circuitBreakerConfig.openDurationMs)}</strong></div>
            </div>
        </div>

        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 4 • ADR-001</span>
                <span class="badge badge-dispatching">L = λ × W</span>
            </div>
            <div class="stage-node-title">Token Bucket (λ) &amp; Semáforo (L)</div>
            <div class="stage-node-desc">
                Controla a taxa de saída contínua (Lazy Refill) e limita o número máximo de chamadas HTTP simultâneas em voo (Backpressure).
            </div>
            <div class="stage-node-stats">
                <div>Tokens Prontos: <strong>${stats.availableTokens.toFixed(1)} / ${queue.rateLimits.maxBurstSize}</strong> (${queue.rateLimits.maxDispatchesPerSecond}/s)</div>
                <div>Semáforo inFlight: <strong>${stats.inFlightCount} / ${queue.rateLimits.maxConcurrentDispatches}</strong></div>
            </div>
        </div>

        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 5 • ADR-005</span>
                <span class="badge ${hasHmac ? "badge-dispatching" : "badge-canceled"}">${hasHmac ? "HMAC-SHA256" : "UNSIGNED"}</span>
            </div>
            <div class="stage-node-title">Disparo HTTP Push Zero-Trust</div>
            <div class="stage-node-desc">
                Adquire Lease (<code>leaseExpiresAtMs</code>), gera <em>Child Span</em> W3C, assina <code>{timestamp}.{taskId}.{body}</code> com HMAC-SHA256 e dispara via Ktor CIO.
            </div>
            <div class="stage-node-stats">
                <div>Assinatura HMAC: <strong>${hasHmac ? "Habilitada" : "Desabilitada"}</strong></div>
                <div>Em Execução (DISPATCHING): <strong>${stats.dispatchingCount}</strong></div>
            </div>
        </div>

        <div class="stage-node">
            <div class="stage-node-header">
                <span class="stage-step-num">Estágio 6 • ADR-003 &amp; 006</span>
                <span class="badge badge-succeeded">Evaluator</span>
            </div>
            <div class="stage-node-title">Backoff 2 Fases, Retry-After &amp; DLQ</div>
            <div class="stage-node-desc">
                Honra <code>Retry-After</code> cooperativo (HTTP 429/503), aplica Fail-Fast em códigos não-retentáveis ou move para DLQ com disparo de Webhook.
            </div>
            <div class="stage-node-stats">
                <div>Fail-Fast Codes: <strong>${nonRetryable}</strong></div>
                <div>Concluídas: <strong>${stats.succeededCount}</strong> • DLQ: <strong>${stats.deadLetterCount}</strong></div>
            </div>
        </div>
    `;
}

function computeClientSideBackoffPreview(minBackoffMs, maxBackoffMs, maxDoublings, maxAttempts) {
    const stepsCount = Math.min(12, Math.max(0, maxAttempts - 1));
    const steps = [];
    for (let retryIndex = 0; retryIndex < stepsCount; retryIndex++) {
        let base;
        if (retryIndex <= maxDoublings) {
            base = minBackoffMs * Math.pow(2, retryIndex);
        } else {
            const step = minBackoffMs * Math.pow(2, maxDoublings);
            base = (retryIndex - maxDoublings + 1) * step;
        }
        const clamped = Math.max(minBackoffMs, Math.min(maxBackoffMs, Math.round(base)));
        steps.push({
            retryIndex,
            attemptNumber: retryIndex + 2,
            phase: retryIndex <= maxDoublings ? "EXPONENTIAL" : "LINEAR",
            baseDelayMs: clamped
        });
    }
    return steps;
}

function updateSimulatorPreview() {
    const minB = parseInt(document.getElementById("sim-min-backoff").value, 10) || 1000;
    const maxB = parseInt(document.getElementById("sim-max-backoff").value, 10) || 16000;
    const maxD = parseInt(document.getElementById("sim-max-doublings").value, 10) || 0;
    const maxA = parseInt(document.getElementById("sim-max-attempts").value, 10) || 5;

    const previewSteps = computeClientSideBackoffPreview(minB, Math.max(minB, maxB), maxD, maxA);
    renderBackoffCurve(
        { retryConfig: { minBackoffMs: minB, maxBackoffMs: maxB, maxDoublings: maxD, maxAttempts: maxA } },
        previewSteps,
        "sim-backoff-preview"
    );
}

function syncSimulatorInputsWithActiveQueue() {
    const active = getActiveQueueItem();
    if (!active) return;
    const rc = active.queue.retryConfig;
    document.getElementById("sim-min-backoff").value = rc.minBackoffMs;
    document.getElementById("sim-max-backoff").value = rc.maxBackoffMs;
    document.getElementById("sim-max-doublings").value = rc.maxDoublings;
    document.getElementById("sim-max-attempts").value = rc.maxAttempts > 0 ? rc.maxAttempts : 8;
    updateSimulatorPreview();
}

function renderTasksTable() {
    const head = document.getElementById("tasks-table-head");
    head.innerHTML = `
        <tr>
            <th>Task Name (ID)</th>
            <th>Prioridade</th>
            <th>Estado</th>
            <th>Destino HTTP</th>
            <th>Tentativas</th>
            <th>Trace ID (W3C)</th>
            <th>Schedule / ETA</th>
            <th>Último Status / Erro</th>
            <th>Ações</th>
        </tr>
    `;

    const tbody = document.getElementById("tasks-table-body");
    if (!state.tasks || state.tasks.length === 0) {
        tbody.innerHTML = `<tr><td colspan="9" class="empty-state">Nenhuma task encontrada para o filtro selecionado.</td></tr>`;
        return;
    }

    const active = getActiveQueueItem();
    const maxAttemptsLabel = active && active.queue.retryConfig.maxAttempts !== -1
        ? active.queue.retryConfig.maxAttempts
        : "∞";

    tbody.innerHTML = state.tasks.map(task => {
        const badgeClass = `badge-${task.state.toLowerCase()}`;
        const statusInfo = task.lastStatusCode
            ? `HTTP ${task.lastStatusCode}`
            : (task.lastErrorMessage ? "Erro" : "—");

        const canRunNow = task.state === "SCHEDULED";
        const canReplay = task.state === "DEAD_LETTER" || task.state === "CANCELED";
        const canCancel = task.state === "SCHEDULED";

        return `
            <tr>
                <td class="mono-cell">${task.taskName}</td>
                <td>${formatPriorityBadge(task.priority || 0)}</td>
                <td><span class="badge ${badgeClass}">${task.state}</span></td>
                <td>
                    <div class="url-cell" title="${task.httpRequest.method} ${task.httpRequest.url}">
                        <strong>${task.httpRequest.method}</strong> ${task.httpRequest.url}
                    </div>
                </td>
                <td class="mono-cell">${task.attemptCount} / ${maxAttemptsLabel} (total: ${task.totalExecutionCount})</td>
                <td class="mono-cell" title="traceparent: ${task.traceparent || ""}">${shortTraceId(task.traceparent)}</td>
                <td class="mono-cell">${formatRelativeTime(task.scheduleTimeMs)}</td>
                <td>
                    <div class="error-snippet" title="${task.lastErrorMessage || statusInfo}">
                        ${task.lastErrorMessage || statusInfo}
                    </div>
                </td>
                <td>
                    <div class="btn-group">
                        <button class="btn btn-sm" data-action="inspect" data-task="${task.taskName}" type="button">Inspecionar</button>
                        ${canRunNow ? `<button class="btn btn-sm btn-primary" data-action="run" data-task="${task.taskName}" type="button">:run</button>` : ""}
                        ${canReplay ? `<button class="btn btn-sm btn-warning" data-action="replay" data-task="${task.taskName}" type="button">:replay</button>` : ""}
                        ${canCancel ? `<button class="btn btn-sm btn-danger" data-action="cancel" data-task="${task.taskName}" type="button">Cancelar</button>` : ""}
                    </div>
                </td>
            </tr>
        `;
    }).join("");

    tbody.querySelectorAll("button[data-action]").forEach(btn => {
        btn.addEventListener("click", async () => {
            const action = btn.getAttribute("data-action");
            const taskName = btn.getAttribute("data-task");
            await handleTaskRowAction(action, taskName);
        });
    });
}

function renderTombstonesTable() {
    const head = document.getElementById("tasks-table-head");
    head.innerHTML = `
        <tr>
            <th>Queue Name</th>
            <th>Task Name Reservado (Tombstone)</th>
            <th>Criada Em</th>
            <th>Expira Em (Janela de Deduplicação)</th>
            <th>Status da Barreira</th>
        </tr>
    `;

    const tbody = document.getElementById("tasks-table-body");
    if (!state.tombstones || state.tombstones.length === 0) {
        tbody.innerHTML = `<tr><td colspan="5" class="empty-state">Nenhuma Tombstone ativa nesta fila.</td></tr>`;
        return;
    }

    tbody.innerHTML = state.tombstones.map(t => `
        <tr>
            <td class="mono-cell">${t.queueName}</td>
            <td class="mono-cell"><strong>${t.taskName}</strong></td>
            <td class="mono-cell">${formatRelativeTime(t.createdAtMs)}</td>
            <td class="mono-cell">${formatRelativeTime(t.expiresAtMs)}</td>
            <td><span class="badge badge-paused">BLOQUEANDO DUPLICATAS (HTTP 409)</span></td>
        </tr>
    `).join("");
}

function renderWorkerFeed() {
    const container = document.getElementById("worker-feed-container");
    if (!state.workerLogs || state.workerLogs.length === 0) {
        container.innerHTML = `<div class="empty-state">Nenhuma entrega registrada pelo Mock Worker ainda.</div>`;
        return;
    }

    container.innerHTML = state.workerLogs.slice(0, 22).map(entry => {
        const isOk = entry.responseStatus >= 200 && entry.responseStatus < 300;
        const isDlqWebhook = entry.type === "DLQ_WEBHOOK";
        const badgeClass = isDlqWebhook
            ? "badge-dead_letter"
            : (isOk ? "badge-succeeded" : "badge-paused");

        const hmacBadge = entry.hmacStatus === "VERIFIED"
            ? `<span class="badge badge-dispatching">HMAC-SHA256 VERIFIED ✓</span>`
            : (entry.hmacStatus === "INVALID" ? `<span class="badge badge-dead_letter">HMAC INVALID</span>` : "");

        const prioBadge = entry.priority ? formatPriorityBadge(entry.priority) : "";

        const headersText = Object.entries(entry.vortexHeaders || {})
            .map(([k, v]) => `${k}=${v}`)
            .join(" • ");

        return `
            <div class="feed-item">
                <div class="feed-item-top">
                    <span>
                        <span class="badge ${badgeClass}">${isDlqWebhook ? "DLQ WEBHOOK" : `HTTP ${entry.responseStatus}`}</span>
                        ${hmacBadge}
                        ${prioBadge}
                        <strong>${entry.method}</strong> ${entry.uri}
                    </span>
                    <span>${new Date(entry.timestampMs).toLocaleTimeString("pt-BR", { hour12: false })}</span>
                </div>
                <div style="font-size: 12px; color: var(--text-primary);">${entry.note}</div>
                <div class="feed-headers">${headersText}</div>
            </div>
        `;
    }).join("");
}

function renderSseEventsConsole() {
    const container = document.getElementById("sse-events-container");
    if (!container) return;
    if (state.sseEvents.length === 0) {
        container.innerHTML = `<div class="empty-state">Aguardando eventos em tempo real do servidor... Dispare um cenário acima!</div>`;
        return;
    }

    container.innerHTML = state.sseEvents.slice(0, 30).map(evt => {
        const badgeClass = evt.type === "TASK_SUCCEEDED"
            ? "badge-succeeded"
            : (evt.type === "TASK_DLQ" || evt.type === "TOMBSTONE_REJECTED" ? "badge-dead_letter" : "badge-scheduled");
        return `
            <div class="feed-item">
                <div class="feed-item-top">
                    <span>
                        <span class="badge ${badgeClass}">${evt.type}</span>
                        <strong>[${evt.queueName}]</strong> ${evt.taskName || ""}
                    </span>
                    <span>${new Date(evt.timestampMs).toLocaleTimeString("pt-BR", { hour12: false })}</span>
                </div>
                <div style="font-size: 12px; color: var(--text-primary);">${evt.message}</div>
                ${evt.traceId ? `<div class="feed-headers">W3C Trace ID: ${evt.traceId}</div>` : ""}
            </div>
        `;
    }).join("");
}

function renderObservabilityView() {
    const m = state.globalMetrics;
    const grid = document.getElementById("global-metrics-grid");
    if (m && grid) {
        const outcomes = m.dispatchesByOutcome || {};
        grid.innerHTML = `
            <div class="metric-box">
                <div class="metric-box-label">Tasks Ingeridas Total</div>
                <div class="metric-box-value">${m.tasksIngestedTotal}</div>
                <div class="metric-box-sub">vortexmq_tasks_ingested_total</div>
            </div>
            <div class="metric-box">
                <div class="metric-box-label">Colisões Tombstone (409)</div>
                <div class="metric-box-value">${m.tasksTombstoneRejectedTotal}</div>
                <div class="metric-box-sub">Duplicatas bloqueadas na entrada</div>
            </div>
            <div class="metric-box">
                <div class="metric-box-label">Latência Média Worker (W)</div>
                <div class="metric-box-value">${m.averageDispatchLatencyMs} ms</div>
                <div class="metric-box-sub">Total de disparos: ${m.dispatchDurationCount}</div>
            </div>
            <div class="metric-box">
                <div class="metric-box-label">Disparos com Sucesso</div>
                <div class="metric-box-value">${outcomes.SUCCESS || 0}</div>
                <div class="metric-box-sub">Retries agendados: ${outcomes.RETRY_SCHEDULED || 0}</div>
            </div>
            <div class="metric-box">
                <div class="metric-box-label">Aberturas Circuit Breaker</div>
                <div class="metric-box-value">${m.circuitBreakerTripsTotal}</div>
                <div class="metric-box-sub">Movidas p/ DLQ: ${outcomes.MOVED_TO_DLQ || 0}</div>
            </div>
        `;
    }

    const attemptsContainer = document.getElementById("recent-attempts-container");
    if (attemptsContainer) {
        if (!state.recentAttempts || state.recentAttempts.length === 0) {
            attemptsContainer.innerHTML = `<div class="empty-state">Nenhuma tentativa registrada ainda.</div>`;
        } else {
            attemptsContainer.innerHTML = state.recentAttempts.map(a => {
                const badge = a.outcome === "SUCCESS"
                    ? "badge-succeeded"
                    : (a.outcome === "MOVED_TO_DLQ" ? "badge-dead_letter" : "badge-scheduled");
                return `
                    <div class="feed-item">
                        <div class="feed-item-top">
                            <span>
                                <span class="badge ${badge}">${a.outcome}</span>
                                <strong>${a.queueName} / ${a.taskName}</strong> (Tentativa #${a.attemptNumber})
                            </span>
                            <span>${a.durationMs}ms • ${a.statusCode ? `HTTP ${a.statusCode}` : "ERR"}</span>
                        </div>
                        <div class="feed-headers">Child Span W3C: ${a.traceparent || "—"}</div>
                        ${a.errorMessage ? `<div style="font-size:11.5px; color: var(--status-crimson);">${a.errorMessage}</div>` : ""}
                    </div>
                `;
            }).join("");
        }
    }

    const promBox = document.getElementById("prometheus-raw-box");
    if (promBox && state.prometheusText) {
        promBox.textContent = state.prometheusText;
    }
}

async function handleTaskRowAction(action, taskName) {
    const q = state.selectedQueueName;
    if (!q) return;

    try {
        if (action === "inspect") {
            const detail = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`);
            openTaskInspectorModal(detail);
        } else if (action === "run") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/run`, { method: "POST" });
            showToast(`Disparo imediato (:run) acionado para '${taskName}'!`);
            await loadAllData();
        } else if (action === "replay") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/replay`, { method: "POST" });
            showToast(`Replay da DLQ (:replay) acionado para '${taskName}'!`);
            await loadAllData();
        } else if (action === "cancel") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`, { method: "DELETE" });
            showToast(`Task '${taskName}' cancelada (Tombstone mantida).`);
            await loadAllData();
        }
    } catch (err) {
        showToast(err.message, true);
    }
}

function openTaskInspectorModal(detail) {
    const { task, attempts } = detail;
    const container = document.getElementById("inspector-content");
    document.getElementById("modal-inspector-title").textContent = `Waterfall Inspector: ${task.taskName}`;

    const maxDuration = Math.max(...attempts.map(a => a.durationMs || 1), 1);

    const attemptsHtml = attempts.length === 0
        ? `<div class="empty-state">Nenhuma tentativa executada ainda (Task aguardando agendamento).</div>`
        : attempts.map(a => {
            const badge = a.outcome === "SUCCESS"
                ? "badge-succeeded"
                : (a.outcome === "MOVED_TO_DLQ" ? "badge-dead_letter" : "badge-scheduled");
            const widthPct = Math.max(6, Math.round(((a.durationMs || 1) / maxDuration) * 100));
            return `
                <div class="feed-item" style="margin-bottom: 8px;">
                    <div class="feed-item-top">
                        <span>
                            <strong>Tentativa #${a.attemptNumber}</strong> •
                            <span class="badge ${badge}">${a.outcome}</span>
                            ${a.statusCode ? `• HTTP ${a.statusCode}` : ""}
                        </span>
                        <span>Latência: ${a.durationMs}ms</span>
                    </div>
                    <div class="meter-bar" style="margin: 4px 0;">
                        <div class="meter-fill" style="width: ${widthPct}%"></div>
                    </div>
                    ${a.traceparent ? `<div class="feed-headers">Child Span W3C traceparent: ${a.traceparent}</div>` : ""}
                    ${a.errorMessage ? `<div style="color: var(--status-crimson); font-family: var(--font-mono); font-size: 12px;">${a.errorMessage}</div>` : ""}
                    ${a.responseSnippet ? `<div class="feed-headers">Resposta Worker: ${a.responseSnippet}</div>` : ""}
                </div>
            `;
        }).join("");

    container.innerHTML = `
        <div style="display: flex; flex-direction: column; gap: 12px;">
            <div class="metric-box">
                <div class="metric-box-label">Metadados, Prioridade, Distributed Tracing &amp; Payload HTTP Push</div>
                <div class="mono-cell" style="margin-top: 6px; display: flex; flex-direction: column; gap: 4px;">
                    <div><strong>ID:</strong> ${task.id} • <strong>Prioridade:</strong> ${task.priority || 0}</div>
                    <div><strong>Root W3C traceparent (Ingestão):</strong> ${task.traceparent}</div>
                    <div><strong>Estado:</strong> ${task.state} (Ciclo atual: ${task.attemptCount} | Execuções totais: ${task.totalExecutionCount})</div>
                    <div><strong>Endpoint:</strong> ${task.httpRequest.method} ${task.httpRequest.url}</div>
                    <div><strong>Body:</strong> <code>${task.httpRequest.body || "(vazio)"}</code></div>
                </div>
            </div>
            <h4 style="font-size: 12.5px; text-transform: uppercase; color: var(--text-secondary);">
                Waterfall de Spans &amp; Tentativas HTTP (${attempts.length})
            </h4>
            <div>${attemptsHtml}</div>
        </div>
    `;

    document.getElementById("modal-inspector").classList.add("open");
}

async function enqueueScenarioTask(options) {
    const q = state.selectedQueueName;
    if (!q) {
        showToast("Selecione ou crie uma fila primeiro.", true);
        return;
    }
    return apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks`, {
        method: "POST",
        body: JSON.stringify(options)
    });
}

function connectRealtimeSseStream() {
    try {
        const es = new EventSource("/api/v1/events/stream");
        const statusText = document.getElementById("sse-status-text");

        es.addEventListener("open", () => {
            statusText.textContent = "SSE: Tempo Real Ativo";
        });

        es.addEventListener("vortex", (e) => {
            try {
                const evt = JSON.parse(e.data);
                state.sseEvents.unshift(evt);
                if (state.sseEvents.length > 60) state.sseEvents.pop();
                renderSseEventsConsole();

                if (evt.type === "CIRCUIT_STATE_CHANGED") {
                    showToast(evt.message, evt.message.includes("ABRIU"));
                }
                loadAllData();
            } catch (_err) {
                loadAllData();
            }
        });

        es.addEventListener("error", () => {
            statusText.textContent = "SSE: Reconectando...";
        });
    } catch (_e) {
        // Fallback polling continues working
    }
}

function setupSpaNavigation() {
    document.querySelectorAll(".nav-view-btn").forEach(btn => {
        btn.addEventListener("click", () => {
            document.querySelectorAll(".nav-view-btn").forEach(b => b.classList.remove("active"));
            btn.classList.add("active");

            const targetId = btn.getAttribute("data-target-view");
            state.activeView = targetId;

            document.querySelectorAll(".spa-view").forEach(v => v.classList.remove("active"));
            const targetEl = document.getElementById(targetId);
            if (targetEl) targetEl.classList.add("active");

            if (targetId === "view-architecture-pipeline") {
                syncSimulatorInputsWithActiveQueue();
                renderPipelineTopology();
            } else if (targetId === "view-observability") {
                loadObservabilityViewData();
            }
        });
    });
}

function setupEventListeners() {
    setupSpaNavigation();

    document.getElementById("btn-refresh-now").addEventListener("click", () => loadAllData());

    // Simulator Live Inputs
    ["sim-min-backoff", "sim-max-backoff", "sim-max-doublings", "sim-max-attempts"].forEach(id => {
        const el = document.getElementById(id);
        if (el) el.addEventListener("input", updateSimulatorPreview);
    });

    document.getElementById("btn-apply-sim-backoff").addEventListener("click", async () => {
        const active = getActiveQueueItem();
        if (!active) return;
        const q = active.queue;
        const minB = parseInt(document.getElementById("sim-min-backoff").value, 10) || 1000;
        const maxB = parseInt(document.getElementById("sim-max-backoff").value, 10) || 16000;
        const maxD = parseInt(document.getElementById("sim-max-doublings").value, 10) || 0;
        const maxA = parseInt(document.getElementById("sim-max-attempts").value, 10) || 5;

        try {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q.name)}`, {
                method: "PATCH",
                body: JSON.stringify({
                    retryConfig: {
                        ...q.retryConfig,
                        minBackoffMs: minB,
                        maxBackoffMs: Math.max(minB, maxB),
                        maxDoublings: maxD,
                        maxAttempts: maxA
                    }
                })
            });
            showToast(`Nova curva de Backoff aplicada na fila '${q.name}'!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Filter Tabs
    document.querySelectorAll(".tab-btn").forEach(btn => {
        btn.addEventListener("click", () => {
            document.querySelectorAll(".tab-btn").forEach(b => b.classList.remove("active"));
            btn.classList.add("active");
            state.selectedFilterState = btn.getAttribute("data-state") || "";
            loadAllData();
        });
    });

    // Queue Action Buttons
    document.getElementById("btn-toggle-pause-queue").addEventListener("click", async () => {
        const active = getActiveQueueItem();
        if (!active) return;
        const action = active.queue.state === "RUNNING" ? "pause" : "resume";
        try {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(active.queue.name)}/${action}`, { method: "POST" });
            showToast(`Fila '${active.queue.name}' → ${action.toUpperCase()}`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    document.getElementById("btn-reset-circuit").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        try {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/reset-circuit`, { method: "POST" });
            showToast(`Circuit Breaker da fila '${q}' resetado para CLOSED.`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    document.getElementById("btn-purge-queue").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        try {
            const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/purge`, { method: "POST" });
            showToast(res.message);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    document.getElementById("btn-replay-all-dlq").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        try {
            const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/replay-dlq`, { method: "POST" });
            showToast(res.message);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // =======================================================================
    // 8 CHAOS & ARCHITECTURAL LAB SCENARIOS
    // =======================================================================

    // 1. Immediate 200 OK + HMAC + W3C Trace
    document.getElementById("btn-scenario-success").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                priority: 0,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200&delayMs=120"),
                    body: JSON.stringify({ scenario: "IMMEDIATE_SUCCESS_HMAC_TRACE", timestamp: Date.now() })
                }
            });
            showToast(`Task '${created.taskName}' disparada com HMAC-SHA256 e W3C traceparent!`);
            setTimeout(loadAllData, 250);
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 2. Fail 2 times with Exponential Backoff then Succeed
    document.getElementById("btn-scenario-backoff").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?failTimes=2&delayMs=100"),
                    body: JSON.stringify({ scenario: "BACKOFF_SELF_HEAL", failFirstAttempts: 2 })
                }
            });
            showToast(`Task '${created.taskName}' criada: falhará 2x com Backoff e passará na 3ª tentativa!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 3. Cooperative Backpressure: HTTP 429 + Retry-After: 4s
    document.getElementById("btn-scenario-retry-after").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=429&failTimes=1&retryAfterSeconds=4"),
                    body: JSON.stringify({ scenario: "COOPERATIVE_RETRY_AFTER_4S" })
                }
            });
            showToast(`Task '${created.taskName}' receberá HTTP 429 com Retry-After: 4s e aguardará +4000ms antes do retry!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 4. Priority Inversion Prevention via Batch Ingestion (/tasks/batch)
    document.getElementById("btn-scenario-priority-batch").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        const batchId = Math.floor(Math.random() * 900 + 100);
        try {
            const tasks = [
                ...[1, 2, 3, 4].map(i => ({
                    name: `batch-${batchId}-low-${i}`,
                    priority: -10,
                    httpRequest: {
                        method: "POST",
                        url: defaultMockWorkerUrl("?status=200&delayMs=700"),
                        body: JSON.stringify({ batchId, role: "LOW_REPORT", item: i })
                    }
                })),
                ...[1, 2].map(i => ({
                    name: `batch-${batchId}-CRITICAL-OTP-${i}`,
                    priority: 20,
                    httpRequest: {
                        method: "POST",
                        url: defaultMockWorkerUrl("?status=200&delayMs=120"),
                        body: JSON.stringify({ batchId, role: "CRITICAL_2FA_OTP", item: i })
                    }
                }))
            ];

            const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/batch`, {
                method: "POST",
                body: JSON.stringify({ tasks })
            });
            showToast(`Lote de ${res.createdCount} tasks enviado! As 2 tasks CRITICAL (20) furam a fila das tasks LOW (-10).`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 5. Trip Circuit Breaker (OPEN)
    document.getElementById("btn-scenario-circuit-trip").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        const batchId = Math.floor(Math.random() * 900 + 100);
        try {
            const tasks = [1, 2, 3, 4, 5, 6].map(i => ({
                name: `outage-${batchId}-node-${i}`,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=503&delayMs=60"),
                    body: JSON.stringify({ scenario: "DOWNSTREAM_OUTAGE", item: i })
                }
            }));
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/batch`, {
                method: "POST",
                body: JSON.stringify({ tasks })
            });
            showToast("Simulando queda do worker (6x HTTP 503): observe o Circuit Breaker abrir (OPEN)!");
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 6. Tombstone Deduplication Collision (409 Conflict)
    document.getElementById("btn-scenario-tombstone").addEventListener("click", async () => {
        const deterministicName = `order-payment-${Math.floor(Date.now() / 10000)}`;
        try {
            await enqueueScenarioTask({
                name: deterministicName,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200"),
                    body: JSON.stringify({ orderId: deterministicName, idempotencyCheck: true })
                }
            });
            await enqueueScenarioTask({
                name: deterministicName,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200"),
                    body: JSON.stringify({ orderId: deterministicName, duplicateAttempt: true })
                }
            });
        } catch (err) {
            showToast(`Barreira Tombstone comprovada! 1ª task aceita, 2ª rejeitada com: ${err.message}`, true);
            await loadAllData();
        }
    });

    // 7. Exhaust retries -> DLQ + Webhook
    document.getElementById("btn-scenario-dlq").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=500&delayMs=80"),
                    body: JSON.stringify({ scenario: "EXHAUST_TO_DLQ", errorSimulation: "DB_DOWN" })
                }
            });
            showToast(`Task '${created.taskName}' criada: falhará com HTTP 500 até entrar na DLQ!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // 8. Delayed Task (+20s)
    document.getElementById("btn-scenario-delayed").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                delaySeconds: 20,
                priority: 10,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200"),
                    body: JSON.stringify({ scenario: "DELAYED_20S" })
                }
            });
            showToast(`Task '${created.taskName}' agendada para daqui a 20s (use :run na Visão 1 para forçar agora)!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Clear logs & console
    document.getElementById("btn-clear-worker-logs").addEventListener("click", async () => {
        await apiFetch("/api/v1/mock-worker/logs", { method: "DELETE" });
        await loadAllData();
    });

    document.getElementById("btn-clear-sse-events").addEventListener("click", () => {
        state.sseEvents = [];
        renderSseEventsConsole();
    });

    // Modals: New Queue & Edit Queue
    const modalQueue = document.getElementById("modal-queue");
    document.getElementById("btn-open-new-queue").addEventListener("click", () => {
        state.isEditingQueue = false;
        document.getElementById("modal-queue-title").textContent = "Criar Nova Fila";
        const nameInput = document.getElementById("input-queue-name");
        nameInput.value = "";
        nameInput.disabled = false;
        document.getElementById("input-non-retryable").value = "";
        document.getElementById("input-hmac-secret").value = "vortex-hmac-secret-2026";
        document.getElementById("input-dlq-webhook").value = defaultMockDlqUrl();
        modalQueue.classList.add("open");
    });

    document.getElementById("btn-open-edit-queue").addEventListener("click", () => {
        const active = getActiveQueueItem();
        if (!active) return;
        state.isEditingQueue = true;
        const q = active.queue;
        document.getElementById("modal-queue-title").textContent = `Configurar Fila: ${q.name}`;
        const nameInput = document.getElementById("input-queue-name");
        nameInput.value = q.name;
        nameInput.disabled = true;

        document.getElementById("input-rate-per-sec").value = q.rateLimits.maxDispatchesPerSecond;
        document.getElementById("input-burst-size").value = q.rateLimits.maxBurstSize;
        document.getElementById("input-max-concurrent").value = q.rateLimits.maxConcurrentDispatches;
        document.getElementById("input-max-attempts").value = q.retryConfig.maxAttempts;
        document.getElementById("input-min-backoff").value = q.retryConfig.minBackoffMs;
        document.getElementById("input-max-backoff").value = q.retryConfig.maxBackoffMs;
        document.getElementById("input-max-doublings").value = q.retryConfig.maxDoublings;
        document.getElementById("input-non-retryable").value = (q.retryConfig.nonRetryableStatusCodes || []).join(",");
        document.getElementById("input-tombstone-ttl").value = q.tombstoneTtlMs;
        document.getElementById("input-cb-threshold").value = q.circuitBreakerConfig ? q.circuitBreakerConfig.failureThreshold : 5;
        document.getElementById("input-cb-open-ms").value = q.circuitBreakerConfig ? q.circuitBreakerConfig.openDurationMs : 15000;
        document.getElementById("input-hmac-secret").value = (q.pushAuthConfig && q.pushAuthConfig.hmacSecret) || "";
        document.getElementById("input-dlq-webhook").value = q.deadLetterConfig.webhookUrl || "";
        modalQueue.classList.add("open");
    });

    const closeQueueModal = () => modalQueue.classList.remove("open");
    document.getElementById("btn-close-queue-modal").addEventListener("click", closeQueueModal);
    document.getElementById("btn-cancel-queue-modal").addEventListener("click", closeQueueModal);

    document.getElementById("form-queue").addEventListener("submit", async (e) => {
        e.preventDefault();
        const name = document.getElementById("input-queue-name").value.trim();
        const nonRetryableCodes = document.getElementById("input-non-retryable").value
            .split(",")
            .map(s => parseInt(s.trim(), 10))
            .filter(n => !isNaN(n) && n >= 100 && n <= 599);

        const payload = {
            name,
            rateLimits: {
                maxDispatchesPerSecond: parseFloat(document.getElementById("input-rate-per-sec").value),
                maxBurstSize: parseInt(document.getElementById("input-burst-size").value, 10),
                maxConcurrentDispatches: parseInt(document.getElementById("input-max-concurrent").value, 10)
            },
            retryConfig: {
                maxAttempts: parseInt(document.getElementById("input-max-attempts").value, 10),
                minBackoffMs: parseInt(document.getElementById("input-min-backoff").value, 10),
                maxBackoffMs: parseInt(document.getElementById("input-max-backoff").value, 10),
                maxDoublings: parseInt(document.getElementById("input-max-doublings").value, 10),
                nonRetryableStatusCodes: nonRetryableCodes,
                respectRetryAfterHeader: true
            },
            circuitBreakerConfig: {
                enabled: true,
                failureThreshold: parseInt(document.getElementById("input-cb-threshold").value, 10),
                openDurationMs: parseInt(document.getElementById("input-cb-open-ms").value, 10)
            },
            pushAuthConfig: {
                hmacSecret: document.getElementById("input-hmac-secret").value.trim() || null
            },
            deadLetterConfig: {
                webhookUrl: document.getElementById("input-dlq-webhook").value.trim() || null
            },
            tombstoneTtlMs: parseInt(document.getElementById("input-tombstone-ttl").value, 10)
        };

        try {
            if (state.isEditingQueue) {
                await apiFetch(`/api/v1/queues/${encodeURIComponent(name)}`, {
                    method: "PATCH",
                    body: JSON.stringify(payload)
                });
                showToast(`Configurações da fila '${name}' atualizadas em tempo real!`);
            } else {
                await apiFetch("/api/v1/queues", {
                    method: "POST",
                    body: JSON.stringify(payload)
                });
                state.selectedQueueName = name;
                showToast(`Fila '${name}' criada com sucesso!`);
            }
            closeQueueModal();
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Modal: Create Custom Task
    const modalTask = document.getElementById("modal-task");
    document.getElementById("btn-open-create-task").addEventListener("click", () => {
        document.getElementById("input-task-name").value = "";
        document.getElementById("input-task-priority").value = "0";
        document.getElementById("input-task-url").value = defaultMockWorkerUrl("?status=200&delayMs=150");
        modalTask.classList.add("open");
    });

    const closeTaskModal = () => modalTask.classList.remove("open");
    document.getElementById("btn-close-task-modal").addEventListener("click", closeTaskModal);
    document.getElementById("btn-cancel-task-modal").addEventListener("click", closeTaskModal);

    document.getElementById("form-task").addEventListener("submit", async (e) => {
        e.preventDefault();
        try {
            const rawName = document.getElementById("input-task-name").value.trim();
            const priority = parseInt(document.getElementById("input-task-priority").value, 10) || 0;
            const delaySeconds = parseInt(document.getElementById("input-task-delay").value, 10) || 0;
            const created = await enqueueScenarioTask({
                name: rawName || null,
                priority,
                delaySeconds: delaySeconds > 0 ? delaySeconds : null,
                dispatchDeadlineMs: parseInt(document.getElementById("input-task-deadline").value, 10),
                httpRequest: {
                    method: document.getElementById("input-task-method").value,
                    url: document.getElementById("input-task-url").value.trim(),
                    body: document.getElementById("input-task-body").value
                }
            });
            closeTaskModal();
            showToast(`Task '${created.taskName}' (priority=${priority}) agendada na fila '${created.queueName}'!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Modal: Task Inspector
    document.getElementById("btn-close-inspector-modal").addEventListener("click", () => {
        document.getElementById("modal-inspector").classList.remove("open");
    });
}

document.addEventListener("DOMContentLoaded", () => {
    setupEventListeners();
    loadAllData().then(() => syncSimulatorInputsWithActiveQueue());
    connectRealtimeSseStream();
    setInterval(loadAllData, 1500);
});
