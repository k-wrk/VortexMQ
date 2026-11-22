const state = {
    queues: [],
    selectedQueueName: null,
    selectedFilterState: "",
    isEditingQueue: false,
    tasks: [],
    tombstones: [],
    workerLogs: []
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
    setTimeout(() => el.remove(), 4200);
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
    } catch (err) {
        console.error("Erro ao carregar dados:", err);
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
            ? `<span class="badge badge-dead_letter">CB: OPEN</span>`
            : (cbState === "HALF_OPEN" ? `<span class="badge badge-paused">CB: HALF</span>` : "");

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

    renderBackoffCurve(queue, backoffSchedulePreview);
}

function renderBackoffCurve(queue, steps) {
    const container = document.getElementById("backoff-curve-container");
    const rc = queue.retryConfig;
    document.getElementById("backoff-formula-summary").textContent =
        `minBackoff=${formatDurationMs(rc.minBackoffMs)} • maxBackoff=${formatDurationMs(rc.maxBackoffMs)} • maxDoublings=${rc.maxDoublings} • maxAttempts=${rc.maxAttempts}`;

    if (!steps || steps.length === 0) {
        container.innerHTML = `<div class="empty-state">Sem retentativas configuradas (maxAttempts = 1).</div>`;
        return;
    }

    const maxDelay = Math.max(...steps.map(s => s.baseDelayMs), 1);

    container.innerHTML = steps.map(step => {
        const heightPx = Math.max(8, Math.round((step.baseDelayMs / maxDelay) * 50));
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

function renderTasksTable() {
    const head = document.getElementById("tasks-table-head");
    head.innerHTML = `
        <tr>
            <th>Task Name (ID)</th>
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
        tbody.innerHTML = `<tr><td colspan="8" class="empty-state">Nenhuma task encontrada para o filtro selecionado.</td></tr>`;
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

    container.innerHTML = state.workerLogs.slice(0, 20).map(entry => {
        const isOk = entry.responseStatus >= 200 && entry.responseStatus < 300;
        const isDlqWebhook = entry.type === "DLQ_WEBHOOK";
        const badgeClass = isDlqWebhook
            ? "badge-dead_letter"
            : (isOk ? "badge-succeeded" : "badge-paused");

        const hmacBadge = entry.hmacStatus === "VERIFIED"
            ? `<span class="badge badge-dispatching">HMAC-SHA256 VERIFIED ✓</span>`
            : (entry.hmacStatus === "INVALID" ? `<span class="badge badge-dead_letter">HMAC INVALID</span>` : "");

        const headersText = Object.entries(entry.vortexHeaders || {})
            .map(([k, v]) => `${k}=${v}`)
            .join(" • ");

        return `
            <div class="feed-item">
                <div class="feed-item-top">
                    <span>
                        <span class="badge ${badgeClass}">${isDlqWebhook ? "DLQ WEBHOOK" : `HTTP ${entry.responseStatus}`}</span>
                        ${hmacBadge}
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
    document.getElementById("modal-inspector-title").textContent = `Task Inspector: ${task.taskName}`;

    const attemptsHtml = attempts.length === 0
        ? `<div class="empty-state">Nenhuma tentativa executada ainda (Task aguardando agendamento).</div>`
        : attempts.map(a => {
            const badge = a.outcome === "SUCCESS"
                ? "badge-succeeded"
                : (a.outcome === "MOVED_TO_DLQ" ? "badge-dead_letter" : "badge-scheduled");
            return `
                <div class="feed-item" style="margin-bottom: 8px;">
                    <div class="feed-item-top">
                        <span>
                            <strong>Tentativa #${a.attemptNumber}</strong> •
                            <span class="badge ${badge}">${a.outcome}</span>
                            ${a.statusCode ? `• HTTP ${a.statusCode}` : ""}
                        </span>
                        <span>Duração: ${a.durationMs}ms</span>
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
                <div class="metric-box-label">Metadados, Distributed Tracing &amp; Payload HTTP Push</div>
                <div class="mono-cell" style="margin-top: 6px;">
                    <div><strong>ID:</strong> ${task.id}</div>
                    <div><strong>W3C traceparent (Ingestão):</strong> ${task.traceparent}</div>
                    <div><strong>Estado:</strong> ${task.state} (Ciclo atual: ${task.attemptCount} | Execuções totais: ${task.totalExecutionCount})</div>
                    <div><strong>Endpoint:</strong> ${task.httpRequest.method} ${task.httpRequest.url}</div>
                    <div><strong>Body:</strong> <code>${task.httpRequest.body || "(vazio)"}</code></div>
                </div>
            </div>
            <h4 style="font-size: 13px; text-transform: uppercase; color: var(--text-secondary);">
                Linha do Tempo de Tentativas (${attempts.length})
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
            statusText.textContent = "SSE Stream: Tempo Real Ativo";
        });

        es.addEventListener("vortex", (e) => {
            try {
                const evt = JSON.parse(e.data);
                if (evt.type === "CIRCUIT_STATE_CHANGED") {
                    showToast(evt.message, evt.message.includes("ABRIU"));
                }
                loadAllData();
            } catch (_err) {
                loadAllData();
            }
        });

        es.addEventListener("error", () => {
            statusText.textContent = "SSE Stream: Reconectando...";
        });
    } catch (_e) {
        // Fallback polling continues working
    }
}

function setupEventListeners() {
    document.getElementById("btn-refresh-now").addEventListener("click", () => loadAllData());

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

    // Lab Scenario 1: Immediate 200 OK + HMAC + W3C Trace
    document.getElementById("btn-scenario-success").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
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

    // Lab Scenario 2: Fail 2 times with Exponential Backoff then Succeed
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

    // Lab Scenario 3: Exhaust retries -> DLQ + Webhook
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

    // Lab Scenario 4: Tombstone Deduplication Collision (409 Conflict)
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

    // Lab Scenario 5: Delayed Task (+15s)
    document.getElementById("btn-scenario-delayed").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                delaySeconds: 15,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200"),
                    body: JSON.stringify({ scenario: "DELAYED_15S" })
                }
            });
            showToast(`Task '${created.taskName}' agendada para daqui a 15s (use :run para forçar agora)!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Lab Scenario 6: Burst 8 slow tasks
    document.getElementById("btn-scenario-burst").addEventListener("click", async () => {
        try {
            const batchId = Math.floor(Math.random() * 900 + 100);
            const promises = [];
            for (let i = 1; i <= 8; i++) {
                promises.push(
                    enqueueScenarioTask({
                        name: `burst-${batchId}-item-${i}`,
                        httpRequest: {
                            method: "POST",
                            url: defaultMockWorkerUrl("?status=200&delayMs=950"),
                            body: JSON.stringify({ batchId, item: i, simulatedLatencyMs: 950 })
                        }
                    })
                );
            }
            await Promise.all(promises);
            showToast("Lote de 8 tasks lentas (950ms) enfileirado! Observe os medidores de Semáforo e Token Bucket.");
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    // Clear worker logs
    document.getElementById("btn-clear-worker-logs").addEventListener("click", async () => {
        await apiFetch("/api/v1/mock-worker/logs", { method: "DELETE" });
        await loadAllData();
    });

    // Modals: New Queue & Edit Queue
    const modalQueue = document.getElementById("modal-queue");
    document.getElementById("btn-open-new-queue").addEventListener("click", () => {
        state.isEditingQueue = false;
        document.getElementById("modal-queue-title").textContent = "Criar Nova Fila";
        const nameInput = document.getElementById("input-queue-name");
        nameInput.value = "";
        nameInput.disabled = false;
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
                maxDoublings: parseInt(document.getElementById("input-max-doublings").value, 10)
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
            const delaySeconds = parseInt(document.getElementById("input-task-delay").value, 10) || 0;
            const created = await enqueueScenarioTask({
                name: rawName || null,
                delaySeconds: delaySeconds > 0 ? delaySeconds : null,
                dispatchDeadlineMs: parseInt(document.getElementById("input-task-deadline").value, 10),
                httpRequest: {
                    method: document.getElementById("input-task-method").value,
                    url: document.getElementById("input-task-url").value.trim(),
                    body: document.getElementById("input-task-body").value
                }
            });
            closeTaskModal();
            showToast(`Task '${created.taskName}' agendada na fila '${created.queueName}'!`);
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
    loadAllData();
    connectRealtimeSseStream();
    setInterval(loadAllData, 1500);
});
