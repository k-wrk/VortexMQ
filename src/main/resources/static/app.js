const SCREEN_META = {
    overview: {
        title: "VortexMQ Overview",
        sub: "Visão executiva do motor HTTP Push, taxa de entrega, resiliência e saúde das filas."
    },
    queues: {
        title: "Queues & Políticas de Fluxo",
        sub: "Gerencie filas, limites da Lei de Little (L = λ × W), Circuit Breaker e simule a curva de Backoff."
    },
    tasks: {
        title: "Tasks Explorer & Waterfall",
        sub: "Pesquise, filtre por estado/prioridade, force execuções (:run) e inspecione Child Spans W3C."
    },
    dlq: {
        title: "DLQ Recovery & Tombstones",
        sub: "Central de reprocessamento (Replay) de falhas definitivas e auditoria de deduplicação (HTTP 409)."
    },
    chaos: {
        title: "Chaos & Load Lab",
        sub: "Dispare 8 cenários arquiteturais em 1 clique e acompanhe o stream SSE ao vivo."
    },
    observability: {
        title: "W3C Distributed Tracing & Prometheus",
        sub: "Entregas Zero-Trust (HMAC-SHA256) no Mock Worker e exposição nativa de métricas /metrics."
    }
};

const state = {
    activeScreen: "overview",
    queues: [],
    selectedQueueName: null,
    taskFilterState: "",
    taskSearchQuery: "",
    isEditingQueue: false,
    tasks: [],
    dlqTasks: [],
    tombstones: [],
    workerLogs: [],
    sseEvents: [],
    globalMetrics: null,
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

function formatPriorityBadge(priority) {
    if (priority >= 20) return `<span class="badge badge-dead_letter">CRITICAL (${priority})</span>`;
    if (priority >= 10) return `<span class="badge badge-paused">HIGH (${priority})</span>`;
    if (priority < 0) return `<span class="badge badge-canceled">LOW (${priority})</span>`;
    return `<span class="badge badge-dispatching">NORMAL (${priority})</span>`;
}

function getActiveQueueItem() {
    return state.queues.find(q => q.queue.name === state.selectedQueueName) || null;
}

// ============================================================================
// THEME MANAGER (LIGHT DEFAULT + DARK TOGGLE)
// ============================================================================
function applyTheme(theme) {
    document.documentElement.setAttribute("data-theme", theme);
    localStorage.setItem("vortexmq-theme", theme);
    const iconEl = document.getElementById("theme-icon-svg");
    if (!iconEl) return;
    if (theme === "dark") {
        iconEl.innerHTML = `<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>`;
    } else {
        iconEl.innerHTML = `
            <circle cx="12" cy="12" r="5"/>
            <line x1="12" y1="1" x2="12" y2="3"/><line x1="12" y1="21" x2="12" y2="23"/>
            <line x1="4.22" y1="4.22" x2="5.64" y2="5.64"/><line x1="18.36" y1="18.36" x2="19.78" y2="19.78"/>
            <line x1="1" y1="12" x2="3" y2="12"/><line x1="21" y1="12" x2="23" y2="12"/>
            <line x1="4.22" y1="19.78" x2="5.64" y2="18.36"/><line x1="18.36" y1="5.64" x2="19.78" y2="4.22"/>
        `;
    }
}

function initTheme() {
    const saved = localStorage.getItem("vortexmq-theme") || "light";
    applyTheme(saved);
}

// ============================================================================
// HASH ROUTER FOR THE 6 SCREENS
// ============================================================================
function navigateToScreen(screenKey, updateHash = true) {
    const valid = SCREEN_META[screenKey] ? screenKey : "overview";
    state.activeScreen = valid;

    if (updateHash && window.location.hash !== `#/${valid}`) {
        window.location.hash = `#/${valid}`;
    }

    document.querySelectorAll(".rail-btn").forEach(btn => {
        btn.classList.toggle("active", btn.getAttribute("data-screen") === valid);
    });
    document.querySelectorAll(".screen").forEach(sec => {
        sec.classList.toggle("active", sec.id === `screen-${valid}`);
    });

    document.getElementById("page-heading").textContent = SCREEN_META[valid].title;
    document.getElementById("page-subheading").textContent = SCREEN_META[valid].sub;

    if (valid === "queues") {
        syncSimulatorInputsWithActiveQueue();
    }
    loadAllData();
}

// ============================================================================
// DATA LOADING
// ============================================================================
async function loadAllData() {
    try {
        const [queues, metricsJson] = await Promise.all([
            apiFetch("/api/v1/queues"),
            apiFetch("/api/v1/metrics").catch(() => null)
        ]);

        state.queues = queues;
        if (metricsJson) state.globalMetrics = metricsJson;

        if (!state.selectedQueueName && queues.length > 0) {
            state.selectedQueueName = queues[0].queue.name;
        } else if (state.selectedQueueName && !queues.some(q => q.queue.name === state.selectedQueueName)) {
            state.selectedQueueName = queues.length > 0 ? queues[0].queue.name : null;
        }

        // Update DLQ badge in rail across all queues
        const totalDlq = queues.reduce((acc, q) => acc + (q.stats.deadLetterCount || 0), 0);
        const dlqBadge = document.getElementById("rail-dlq-badge");
        if (dlqBadge) {
            dlqBadge.textContent = String(totalDlq);
            dlqBadge.classList.toggle("zero", totalDlq === 0);
        }

        renderGlobalQueueSelect();

        if (state.selectedQueueName) {
            const encodedQ = encodeURIComponent(state.selectedQueueName);
            const [tasksRes, dlqRes, tombRes, logsRes] = await Promise.all([
                apiFetch(`/api/v1/queues/${encodedQ}/tasks${state.taskFilterState ? `?state=${encodeURIComponent(state.taskFilterState)}` : ""}`),
                apiFetch(`/api/v1/queues/${encodedQ}/tasks?state=DEAD_LETTER`),
                apiFetch(`/api/v1/queues/${encodedQ}/tombstones`),
                apiFetch("/api/v1/mock-worker/logs")
            ]);
            state.tasks = tasksRes || [];
            state.dlqTasks = dlqRes || [];
            state.tombstones = (tombRes && tombRes.tombstones) || [];
            state.workerLogs = logsRes || [];
        }

        if (state.activeScreen === "overview") {
            renderOverviewScreen();
        } else if (state.activeScreen === "queues") {
            renderQueuesCatalogScreen();
        } else if (state.activeScreen === "tasks") {
            renderTasksExplorerScreen();
        } else if (state.activeScreen === "dlq") {
            renderDlqAndTombstonesScreen();
        } else if (state.activeScreen === "observability") {
            const promText = await fetch("/metrics").then(r => r.text()).catch(() => "");
            state.prometheusText = promText;
            renderObservabilityScreen();
        }
    } catch (err) {
        console.error("Erro ao sincronizar dados:", err);
    }
}

function renderGlobalQueueSelect() {
    const select = document.getElementById("global-queue-select");
    if (!select) return;
    select.innerHTML = state.queues.map(item => {
        const q = item.queue;
        const selected = q.name === state.selectedQueueName ? "selected" : "";
        return `<option value="${q.name}" ${selected}>${q.name} (${q.state})</option>`;
    }).join("");
}

// ============================================================================
// SCREEN 1: OVERVIEW RENDERERS
// ============================================================================
function renderOverviewScreen() {
    const active = getActiveQueueItem();
    if (!active) return;

    const { queue, stats, activeTombstonesCount } = active;
    const cb = stats.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 4 };
    const m = state.globalMetrics || {
        tasksIngestedTotal: 0,
        tasksTombstoneRejectedTotal: 0,
        dispatchesByOutcome: {},
        dispatchDurationCount: 0,
        averageDispatchLatencyMs: 0,
        circuitBreakerTripsTotal: 0
    };
    const outcomes = m.dispatchesByOutcome || {};
    const okTotal = outcomes.SUCCESS || 0;
    const retryTotal = outcomes.RETRY_SCHEDULED || 0;
    const dlqTotal = outcomes.MOVED_TO_DLQ || 0;
    const totalAttempts = m.dispatchDurationCount || (okTotal + retryTotal + dlqTotal);

    // 1. Hero KPIs
    document.getElementById("hero-ingested-val").textContent = m.tasksIngestedTotal.toLocaleString("pt-BR");
    document.getElementById("hero-ingested-trend").textContent = `↗ ${state.queues.length} fila(s) ativa(s)`;

    document.getElementById("hero-throughput-val").textContent = `${queue.rateLimits.maxDispatchesPerSecond}/s`;
    document.getElementById("hero-tokens-trend").textContent =
        `Tokens: ${stats.availableTokens.toFixed(1)} / ${queue.rateLimits.maxBurstSize}`;

    const avgW = Math.round(m.averageDispatchLatencyMs || 0);
    document.getElementById("hero-latency-val").textContent = `${avgW} ms`;
    document.getElementById("hero-inflight-trend").textContent =
        `Semáforo L: ${stats.inFlightCount} / ${queue.rateLimits.maxConcurrentDispatches}`;

    // 2. Frosted Insight Deck
    const insightHeadline = document.getElementById("insight-headline-text");
    const insightSub = document.getElementById("insight-sub-text");
    if (cb.state === "OPEN") {
        insightHeadline.textContent = `Circuit Breaker ABERTO na fila ${queue.name}`;
        insightSub.textContent = `Disparos pausados temporariamente para proteger o worker downstream após ${cb.consecutiveFailures} falhas.`;
    } else if (stats.deadLetterCount > 0) {
        insightHeadline.textContent = `${stats.deadLetterCount} task(s) aguardando Replay na DLQ`;
        insightSub.textContent = `Acesse a tela 4 (DLQ & Tombstones) para inspecionar o motivo da falha e reprocessar.`;
    } else {
        insightHeadline.textContent = `Fila ${queue.name} operando em regime nominal`;
        const hasHmac = Boolean(queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret);
        insightSub.textContent = `${hasHmac ? "HMAC-SHA256 Zero-Trust ativo" : "Sem HMAC"} • W3C traceparent ativo • Circuit Breaker ${cb.state}`;
    }

    // 3. Capsule Stacked Bars Card
    document.getElementById("capsule-queue-subtitle").textContent = `Fila ativa: ${queue.name}`;
    const qBadge = document.getElementById("capsule-queue-badge");
    qBadge.textContent = queue.state;
    qBadge.className = `badge ${queue.state === "RUNNING" ? "badge-running" : "badge-paused"}`;

    document.getElementById("capsule-ok-val").textContent = String(stats.succeededCount);
    document.getElementById("capsule-pending-val").textContent = `${stats.scheduledCount} / ${stats.deadLetterCount}`;

    const maxCap = Math.max(stats.succeededCount, stats.scheduledCount, stats.deadLetterCount, 4);
    const okPct = Math.max(12, Math.round((stats.succeededCount / maxCap) * 100));
    const schedPct = Math.max(12, Math.round((stats.scheduledCount / maxCap) * 100));
    const dlqPct = Math.max(10, Math.round((stats.deadLetterCount / maxCap) * 100));

    document.getElementById("capsule-bars-container").innerHTML = `
        <div class="capsule-col">
            <span class="capsule-val-label">${stats.succeededCount}</span>
            <div class="capsule-track"><div class="capsule-fill blue" style="height:${okPct}%"></div></div>
            <span class="capsule-name-label">2xx OK</span>
        </div>
        <div class="capsule-col">
            <span class="capsule-val-label">${stats.scheduledCount}</span>
            <div class="capsule-track"><div class="capsule-fill emerald" style="height:${schedPct}%"></div></div>
            <span class="capsule-name-label">Scheduled</span>
        </div>
        <div class="capsule-col">
            <span class="capsule-val-label">${stats.deadLetterCount}</span>
            <div class="capsule-track"><div class="capsule-fill amber" style="height:${dlqPct}%"></div></div>
            <span class="capsule-name-label">DLQ</span>
        </div>
    `;

    // 4. Delivery Success Rate Segmented Arc Gauge
    const successRate = totalAttempts > 0 ? ((okTotal / totalAttempts) * 100) : 100;
    const arcPath = document.getElementById("overview-arc-path");
    if (arcPath) {
        const dashOffset = Math.round(261 * (1 - Math.min(100, Math.max(0, successRate)) / 100));
        arcPath.setAttribute("stroke-dashoffset", String(dashOffset));
    }
    document.getElementById("overview-arc-pct").textContent = `${successRate.toFixed(1)}%`;
    document.getElementById("arc-total-dispatches").textContent = String(totalAttempts);
    document.getElementById("arc-total-success").textContent = String(okTotal);

    // 5. Architecture Health Radar (Hexagon SVG)
    renderRadarHexagonSvg(queue, stats, cb, successRate);

    // 6. Risk & Resilience Alerts
    const cbRatio = Math.min(100, Math.round((cb.consecutiveFailures / Math.max(1, cb.failureThreshold)) * 100));
    document.getElementById("risk-cb-label").textContent = `${cb.consecutiveFailures} / ${cb.failureThreshold}`;
    document.getElementById("risk-cb-bar").style.width = `${Math.max(6, cbRatio)}%`;
    document.getElementById("risk-cb-max").textContent = `Threshold: ${cb.failureThreshold} (${cb.state})`;

    const tombRej = m.tasksTombstoneRejectedTotal || 0;
    const tombRatio = Math.min(100, Math.round((tombRej / Math.max(5, tombRej + 2)) * 100));
    document.getElementById("risk-tomb-label").textContent = `${tombRej} Bloqueadas`;
    document.getElementById("risk-tomb-bar").style.width = `${Math.max(6, tombRatio)}%`;
    document.getElementById("risk-tomb-active").textContent = `Tombstones Ativas: ${activeTombstonesCount}`;

    const riskPill = document.getElementById("risk-status-pill");
    if (cb.state === "OPEN" || stats.deadLetterCount > 2) {
        riskPill.textContent = "High Risk";
        riskPill.className = "badge badge-dead_letter";
    } else if (cb.consecutiveFailures > 0 || stats.deadLetterCount > 0) {
        riskPill.textContent = "Watch";
        riskPill.className = "badge badge-paused";
    } else {
        riskPill.textContent = "Low Risk";
        riskPill.className = "badge badge-running";
    }

    // 7. Equalizer Card (Quad Mini Stats + Vertical Spike Bars)
    document.getElementById("quad-ok-val").textContent = String(okTotal);
    document.getElementById("quad-retry-val").textContent = String(retryTotal);
    document.getElementById("quad-dlq-val").textContent = String(dlqTotal);
    document.getElementById("quad-cb-val").textContent = String(m.circuitBreakerTripsTotal || 0);
    renderEqualizerSvg(avgW);
}

function renderRadarHexagonSvg(queue, stats, cb, successRate) {
    const container = document.getElementById("overview-radar-svg");
    if (!container) return;

    const rateHeadroom = Math.min(1, stats.availableTokens / Math.max(1, queue.rateLimits.maxBurstSize));
    const concHeadroom = Math.max(0.15, 1 - (stats.inFlightCount / Math.max(1, queue.rateLimits.maxConcurrentDispatches)));
    const circuitScore = cb.state === "CLOSED" ? 0.96 : (cb.state === "HALF_OPEN" ? 0.55 : 0.2);
    const hmacScore = (queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret) ? 0.95 : 0.45;
    const dlqScore = stats.deadLetterCount === 0 ? 0.95 : Math.max(0.25, 1 - stats.deadLetterCount * 0.15);
    const slaScore = Math.max(0.2, successRate / 100);

    const axes = [
        { label: "Rate λ", val: rateHeadroom },
        { label: "Semáforo L", val: concHeadroom },
        { label: "Circuit", val: circuitScore },
        { label: "HMAC Auth", val: hmacScore },
        { label: "DLQ Clean", val: dlqScore },
        { label: "SLA 2xx", val: slaScore }
    ];

    const cx = 125;
    const cy = 96;
    const maxR = 62;

    const hexPoints = (scale) => axes.map((_, i) => {
        const angle = (Math.PI / 3) * i - Math.PI / 2;
        return `${Math.round(cx + Math.cos(angle) * maxR * scale)},${Math.round(cy + Math.sin(angle) * maxR * scale)}`;
    }).join(" ");

    const dataPoints = axes.map((a, i) => {
        const angle = (Math.PI / 3) * i - Math.PI / 2;
        const r = maxR * Math.max(0.22, a.val);
        return `${Math.round(cx + Math.cos(angle) * r)},${Math.round(cy + Math.sin(angle) * r)}`;
    }).join(" ");

    const labelsSvg = axes.map((a, i) => {
        const angle = (Math.PI / 3) * i - Math.PI / 2;
        const lx = Math.round(cx + Math.cos(angle) * (maxR + 22));
        const ly = Math.round(cy + Math.sin(angle) * (maxR + 17)) + 3;
        return `<text x="${lx}" y="${ly}" text-anchor="middle" fill="var(--text-secondary)" font-size="9.5" font-weight="600">${a.label}</text>`;
    }).join("");

    container.innerHTML = `
        <svg viewBox="0 0 250 192" width="100%" height="186">
            <polygon points="${hexPoints(1)}" fill="none" stroke="var(--border-strong)" stroke-width="1"/>
            <polygon points="${hexPoints(0.66)}" fill="none" stroke="var(--border-card)" stroke-width="1"/>
            <polygon points="${hexPoints(0.33)}" fill="none" stroke="var(--border-card)" stroke-width="1"/>
            <polygon points="${dataPoints}" fill="rgba(34, 197, 94, 0.24)" stroke="#22c55e" stroke-width="2"/>
            ${labelsSvg}
        </svg>
    `;
}

function renderEqualizerSvg(avgW) {
    const container = document.getElementById("overview-equalizer-svg");
    if (!container) return;

    const logs = (state.workerLogs || []).slice(0, 18).reverse();
    const bars = [];
    for (let i = 0; i < 18; i++) {
        if (i < logs.length) {
            const entry = logs[i];
            const ok = entry.responseStatus >= 200 && entry.responseStatus < 300;
            bars.push({ val: Math.max(25, entry.simulatedDelayMs || avgW || 80), ok });
        } else {
            bars.push({ val: 18 + ((i * 23) % 75), ok: i % 5 !== 0 });
        }
    }

    const maxV = Math.max(...bars.map(b => b.val), 140);
    const w = 360;
    const h = 136;
    const step = w / bars.length;

    const rects = bars.map((b, i) => {
        const barH = Math.max(12, Math.round((b.val / maxV) * 104));
        const x = Math.round(i * step + 6);
        const y = h - 20 - barH;
        const fill = b.ok ? "#22c55e" : "#94a3b8";
        return `<rect x="${x}" y="${y}" width="6" height="${barH}" rx="3" fill="${fill}" opacity="${b.ok ? "0.88" : "0.45"}"/>`;
    }).join("");

    container.innerHTML = `
        <svg viewBox="0 0 ${w} ${h}" width="100%" height="100%">
            ${rects}
            <text x="6" y="${h - 4}" fill="var(--text-muted)" font-size="10" font-family="JetBrains Mono">Disparos Anteriores</text>
            <text x="${w - 6}" y="${h - 4}" text-anchor="end" fill="var(--text-muted)" font-size="10" font-family="JetBrains Mono">Agora (Live)</text>
        </svg>
    `;
}

// ============================================================================
// SCREEN 2: QUEUES CATALOG & INTERACTIVE BACKOFF SIMULATOR
// ============================================================================
function renderQueuesCatalogScreen() {
    const container = document.getElementById("queues-catalog-container");
    if (!container) return;

    if (state.queues.length === 0) {
        container.innerHTML = `<div class="empty-state">Nenhuma fila criada ainda. Clique em "+ Nova Fila" acima.</div>`;
        return;
    }

    container.innerHTML = state.queues.map(item => {
        const q = item.queue;
        const s = item.stats;
        const cb = s.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 4 };
        const isSelected = q.name === state.selectedQueueName;
        const hasHmac = Boolean(q.pushAuthConfig && q.pushAuthConfig.hmacSecret);
        const tokenPct = Math.min(100, Math.round((s.availableTokens / Math.max(1, q.rateLimits.maxBurstSize)) * 100));
        const concPct = Math.min(100, Math.round((s.inFlightCount / Math.max(1, q.rateLimits.maxConcurrentDispatches)) * 100));

        return `
            <article class="queue-card ${isSelected ? "selected" : ""}">
                <div class="card-head" style="margin-bottom:0;">
                    <div>
                        <h3 class="card-title" style="font-family:var(--font-mono);">${q.name}</h3>
                        <div class="card-subtitle">TTL Tombstone: ${formatDurationMs(q.tombstoneTtlMs)} • maxAttempts: ${q.retryConfig.maxAttempts}</div>
                    </div>
                    <div class="btn-group">
                        <span class="badge ${q.state === "RUNNING" ? "badge-running" : "badge-paused"}">${q.state}</span>
                        <span class="badge ${cb.state === "CLOSED" ? "badge-running" : "badge-dead_letter"}">CB:${cb.state}</span>
                        ${hasHmac ? `<span class="badge badge-dispatching">HMAC</span>` : ""}
                    </div>
                </div>

                <div class="queue-card-metrics">
                    <div class="q-metric-pill"><div class="val">${s.scheduledCount}</div><div class="lbl">Sched</div></div>
                    <div class="q-metric-pill"><div class="val">${s.inFlightCount}</div><div class="lbl">InFlight</div></div>
                    <div class="q-metric-pill"><div class="val">${s.succeededCount}</div><div class="lbl">2xx OK</div></div>
                    <div class="q-metric-pill"><div class="val" style="color:var(--accent-rose);">${s.deadLetterCount}</div><div class="lbl">DLQ</div></div>
                </div>

                <div style="display:flex;flex-direction:column;gap:8px;font-size:11.5px;">
                    <div>
                        <div style="display:flex;justify-content:space-between;">
                            <span style="color:var(--text-secondary);">Token Bucket (${q.rateLimits.maxDispatchesPerSecond}/s)</span>
                            <span class="mono-cell">${s.availableTokens.toFixed(1)} / ${q.rateLimits.maxBurstSize}</span>
                        </div>
                        <div class="meter-track"><div class="meter-fill" style="width:${tokenPct}%"></div></div>
                    </div>
                    <div>
                        <div style="display:flex;justify-content:space-between;">
                            <span style="color:var(--text-secondary);">Semáforo Concorrência (L)</span>
                            <span class="mono-cell">${s.inFlightCount} / ${q.rateLimits.maxConcurrentDispatches}</span>
                        </div>
                        <div class="meter-track"><div class="meter-fill blue" style="width:${concPct}%"></div></div>
                    </div>
                </div>

                <div class="btn-group" style="margin-top:auto;padding-top:6px;">
                    <button class="btn btn-sm btn-primary" data-q-action="select" data-q="${q.name}" type="button">${isSelected ? "Fila Selecionada ✓" : "Selecionar"}</button>
                    <button class="btn btn-sm" data-q-action="edit" data-q="${q.name}" type="button">Configurar</button>
                    <button class="btn btn-sm" data-q-action="toggle-pause" data-q="${q.name}" type="button">${q.state === "RUNNING" ? "Pausar" : "Retomar"}</button>
                    ${cb.state !== "CLOSED" ? `<button class="btn btn-sm btn-warning" data-q-action="reset-cb" data-q="${q.name}" type="button">Reset CB</button>` : ""}
                </div>
            </article>
        `;
    }).join("");

    container.querySelectorAll("button[data-q-action]").forEach(btn => {
        btn.addEventListener("click", async () => {
            const action = btn.getAttribute("data-q-action");
            const qName = btn.getAttribute("data-q");
            if (action === "select") {
                state.selectedQueueName = qName;
                syncSimulatorInputsWithActiveQueue();
                await loadAllData();
            } else if (action === "edit") {
                state.selectedQueueName = qName;
                openEditQueueModal();
            } else if (action === "toggle-pause") {
                const item = state.queues.find(x => x.queue.name === qName);
                const endpoint = item && item.queue.state === "RUNNING" ? "pause" : "resume";
                await apiFetch(`/api/v1/queues/${encodeURIComponent(qName)}/${endpoint}`, { method: "POST" });
                showToast(`Fila '${qName}' → ${endpoint.toUpperCase()}`);
                await loadAllData();
            } else if (action === "reset-cb") {
                await apiFetch(`/api/v1/queues/${encodeURIComponent(qName)}/reset-circuit`, { method: "POST" });
                showToast(`Circuit Breaker da fila '${qName}' resetado para CLOSED.`);
                await loadAllData();
            }
        });
    });

    updateSimulatorPreview();
}

function updateSimulatorPreview() {
    const container = document.getElementById("sim-backoff-bars");
    if (!container) return;

    const minB = parseInt(document.getElementById("sim-min-backoff").value, 10) || 1000;
    const maxB = Math.max(minB, parseInt(document.getElementById("sim-max-backoff").value, 10) || 16000);
    const maxD = parseInt(document.getElementById("sim-max-doublings").value, 10) || 0;
    const maxA = parseInt(document.getElementById("sim-max-attempts").value, 10) || 5;

    const stepsCount = Math.min(10, Math.max(0, maxA - 1));
    if (stepsCount === 0) {
        container.innerHTML = `<div class="empty-state">Sem retentativas (maxAttempts = 1).</div>`;
        return;
    }

    const steps = [];
    for (let i = 0; i < stepsCount; i++) {
        let base = i <= maxD
            ? minB * Math.pow(2, i)
            : (i - maxD + 1) * (minB * Math.pow(2, maxD));
        base = Math.max(minB, Math.min(maxB, Math.round(base)));
        steps.push({ attempt: i + 2, phase: i <= maxD ? "EXP" : "LIN", delayMs: base });
    }

    const maxDelay = Math.max(...steps.map(s => s.delayMs), 1);
    container.innerHTML = steps.map(s => {
        const h = Math.max(14, Math.round((s.delayMs / maxDelay) * 84));
        return `
            <div class="backoff-step-col">
                <span class="mono-cell" style="font-size:11px;font-weight:700;">+${formatDurationMs(s.delayMs)}</span>
                <div class="backoff-bar-stick ${s.phase === "LIN" ? "linear" : ""}" style="height:${h}px"></div>
                <span class="mono-cell" style="font-size:10px;color:var(--text-muted);">#${s.attempt} ${s.phase}</span>
            </div>
        `;
    }).join("");
}

function syncSimulatorInputsWithActiveQueue() {
    const active = getActiveQueueItem();
    if (!active) return;
    const rc = active.queue.retryConfig;
    document.getElementById("sim-min-backoff").value = rc.minBackoffMs;
    document.getElementById("sim-max-backoff").value = rc.maxBackoffMs;
    document.getElementById("sim-max-doublings").value = rc.maxDoublings;
    document.getElementById("sim-max-attempts").value = rc.maxAttempts > 0 ? rc.maxAttempts : 6;
    updateSimulatorPreview();
}

// ============================================================================
// SCREEN 3: TASKS EXPLORER
// ============================================================================
function renderTasksExplorerScreen() {
    const tbody = document.getElementById("tasks-explorer-tbody");
    if (!tbody) return;

    const q = state.taskSearchQuery.trim().toLowerCase();
    const filtered = state.tasks.filter(t => {
        if (!q) return true;
        return t.taskName.toLowerCase().includes(q) ||
            (t.traceparent && t.traceparent.toLowerCase().includes(q)) ||
            t.httpRequest.url.toLowerCase().includes(q);
    });

    if (filtered.length === 0) {
        tbody.innerHTML = `<tr><td colspan="9" class="empty-state">Nenhuma task encontrada para os filtros atuais.</td></tr>`;
        return;
    }

    const active = getActiveQueueItem();
    const maxAttemptsLabel = active && active.queue.retryConfig.maxAttempts !== -1
        ? active.queue.retryConfig.maxAttempts
        : "∞";

    tbody.innerHTML = filtered.map(task => {
        const badgeClass = `badge-${task.state.toLowerCase()}`;
        const statusInfo = task.lastStatusCode ? `HTTP ${task.lastStatusCode}` : (task.lastErrorMessage ? "Erro" : "—");
        const canRun = task.state === "SCHEDULED";
        const canReplay = task.state === "DEAD_LETTER" || task.state === "CANCELED";
        const canCancel = task.state === "SCHEDULED";

        return `
            <tr>
                <td class="mono-cell"><strong>${task.taskName}</strong></td>
                <td>${formatPriorityBadge(task.priority || 0)}</td>
                <td><span class="badge ${badgeClass}">${task.state}</span></td>
                <td><div class="url-cell" title="${task.httpRequest.url}"><strong>${task.httpRequest.method}</strong> ${task.httpRequest.url}</div></td>
                <td class="mono-cell">${task.attemptCount} / ${maxAttemptsLabel} (tot: ${task.totalExecutionCount})</td>
                <td class="mono-cell" title="${task.traceparent || ""}">${shortTraceId(task.traceparent)}</td>
                <td class="mono-cell">${formatRelativeTime(task.scheduleTimeMs)}</td>
                <td><div class="error-snippet" title="${task.lastErrorMessage || statusInfo}">${task.lastErrorMessage || statusInfo}</div></td>
                <td>
                    <div class="btn-group">
                        <button class="btn btn-sm" data-task-action="inspect" data-task="${task.taskName}" type="button">Waterfall</button>
                        ${canRun ? `<button class="btn btn-sm btn-primary" data-task-action="run" data-task="${task.taskName}" type="button">:run</button>` : ""}
                        ${canReplay ? `<button class="btn btn-sm btn-warning" data-task-action="replay" data-task="${task.taskName}" type="button">:replay</button>` : ""}
                        ${canCancel ? `<button class="btn btn-sm btn-danger" data-task-action="cancel" data-task="${task.taskName}" type="button">Cancelar</button>` : ""}
                    </div>
                </td>
            </tr>
        `;
    }).join("");

    tbody.querySelectorAll("button[data-task-action]").forEach(btn => {
        btn.addEventListener("click", async () => {
            await handleTaskAction(btn.getAttribute("data-task-action"), btn.getAttribute("data-task"));
        });
    });
}

// ============================================================================
// SCREEN 4: DLQ RECOVERY & TOMBSTONE REGISTRY
// ============================================================================
function renderDlqAndTombstonesScreen() {
    const dlqBody = document.getElementById("dlq-table-tbody");
    if (dlqBody) {
        if (state.dlqTasks.length === 0) {
            dlqBody.innerHTML = `<tr><td colspan="4" class="empty-state">Nenhuma task na Dead Letter Queue desta fila.</td></tr>`;
        } else {
            dlqBody.innerHTML = state.dlqTasks.map(task => `
                <tr>
                    <td class="mono-cell"><strong>${task.taskName}</strong></td>
                    <td class="mono-cell">${task.attemptCount} (tot: ${task.totalExecutionCount})</td>
                    <td><div class="error-snippet" title="${task.lastErrorMessage || ""}">${task.lastErrorMessage || "Max attempts exhausted"}</div></td>
                    <td>
                        <div class="btn-group">
                            <button class="btn btn-sm" data-dlq-action="inspect" data-task="${task.taskName}" type="button">Inspecionar</button>
                            <button class="btn btn-sm btn-warning" data-dlq-action="replay" data-task="${task.taskName}" type="button">:replay</button>
                        </div>
                    </td>
                </tr>
            `).join("");

            dlqBody.querySelectorAll("button[data-dlq-action]").forEach(btn => {
                btn.addEventListener("click", async () => {
                    await handleTaskAction(btn.getAttribute("data-dlq-action"), btn.getAttribute("data-task"));
                });
            });
        }
    }

    const tombBody = document.getElementById("tombstones-table-tbody");
    const tombBadge = document.getElementById("dlq-tombstone-count-badge");
    if (tombBadge) tombBadge.textContent = `${state.tombstones.length} ativas`;

    if (tombBody) {
        if (state.tombstones.length === 0) {
            tombBody.innerHTML = `<tr><td colspan="3" class="empty-state">Nenhuma Tombstone ativa nesta fila.</td></tr>`;
        } else {
            tombBody.innerHTML = state.tombstones.map(t => `
                <tr>
                    <td class="mono-cell"><strong>${t.taskName}</strong></td>
                    <td class="mono-cell">${formatRelativeTime(t.createdAtMs)}</td>
                    <td class="mono-cell">${formatRelativeTime(t.expiresAtMs)}</td>
                </tr>
            `).join("");
        }
    }
}

// ============================================================================
// SCREEN 5 & 6: SSE CONSOLE & OBSERVABILITY
// ============================================================================
function renderSseConsole() {
    const container = document.getElementById("sse-console-list");
    if (!container) return;
    if (state.sseEvents.length === 0) {
        container.innerHTML = `<div class="empty-state">Aguardando eventos em tempo real... Dispare um cenário ao lado!</div>`;
        return;
    }

    container.innerHTML = state.sseEvents.slice(0, 35).map(evt => {
        const badgeClass = evt.type === "TASK_SUCCEEDED"
            ? "badge-succeeded"
            : (evt.type === "TASK_DLQ" || evt.type === "TOMBSTONE_REJECTED" ? "badge-dead_letter" : "badge-scheduled");
        return `
            <div class="feed-item">
                <div class="feed-top">
                    <span><span class="badge ${badgeClass}">${evt.type}</span> <strong>[${evt.queueName}]</strong> ${evt.taskName || ""}</span>
                    <span style="color:var(--text-muted);">${new Date(evt.timestampMs).toLocaleTimeString("pt-BR", { hour12: false })}</span>
                </div>
                <div style="font-size:12px;">${evt.message}</div>
                ${evt.traceId ? `<div class="feed-headers">W3C Trace ID: ${evt.traceId}</div>` : ""}
            </div>
        `;
    }).join("");
}

function renderObservabilityScreen() {
    const feed = document.getElementById("obs-worker-feed");
    if (feed) {
        if (state.workerLogs.length === 0) {
            feed.innerHTML = `<div class="empty-state">Nenhuma entrega registrada pelo Mock Worker ainda.</div>`;
        } else {
            feed.innerHTML = state.workerLogs.slice(0, 25).map(entry => {
                const isOk = entry.responseStatus >= 200 && entry.responseStatus < 300;
                const isDlq = entry.type === "DLQ_WEBHOOK";
                const badgeClass = isDlq ? "badge-dead_letter" : (isOk ? "badge-succeeded" : "badge-paused");
                const hmacBadge = entry.hmacStatus === "VERIFIED"
                    ? `<span class="badge badge-dispatching">HMAC VERIFIED ✓</span>`
                    : (entry.hmacStatus === "INVALID" ? `<span class="badge badge-dead_letter">HMAC INVALID</span>` : "");

                const headersText = Object.entries(entry.vortexHeaders || {})
                    .map(([k, v]) => `${k}=${v}`)
                    .join(" • ");

                return `
                    <div class="feed-item">
                        <div class="feed-top">
                            <span>
                                <span class="badge ${badgeClass}">${isDlq ? "DLQ WEBHOOK" : `HTTP ${entry.responseStatus}`}</span>
                                ${hmacBadge}
                                ${entry.priority ? formatPriorityBadge(entry.priority) : ""}
                                <strong>${entry.method}</strong> ${entry.uri}
                            </span>
                            <span style="color:var(--text-muted);">${new Date(entry.timestampMs).toLocaleTimeString("pt-BR", { hour12: false })}</span>
                        </div>
                        <div style="font-size:12px;">${entry.note}</div>
                        <div class="feed-headers">${headersText}</div>
                    </div>
                `;
            }).join("");
        }
    }

    const promEl = document.getElementById("obs-prometheus-raw");
    if (promEl && state.prometheusText) {
        promEl.textContent = state.prometheusText;
    }
}

// ============================================================================
// ACTIONS & MODALS
// ============================================================================
async function handleTaskAction(action, taskName) {
    const q = state.selectedQueueName;
    if (!q) return;
    try {
        if (action === "inspect") {
            const detail = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`);
            openTaskInspectorModal(detail);
        } else if (action === "run") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/run`, { method: "POST" });
            showToast(`Execução imediata (:run) acionada para '${taskName}'!`);
            await loadAllData();
        } else if (action === "replay") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/replay`, { method: "POST" });
            showToast(`Replay da DLQ (:replay) acionado para '${taskName}'!`);
            await loadAllData();
        } else if (action === "cancel") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`, { method: "DELETE" });
            showToast(`Task '${taskName}' cancelada (Tombstone preservada).`);
            await loadAllData();
        }
    } catch (err) {
        showToast(err.message, true);
    }
}

function openTaskInspectorModal(detail) {
    const { task, attempts } = detail;
    document.getElementById("modal-inspector-title").textContent = `Waterfall W3C: ${task.taskName}`;

    const maxD = Math.max(...attempts.map(a => a.durationMs || 1), 1);
    const attemptsHtml = attempts.length === 0
        ? `<div class="empty-state">Nenhuma tentativa executada ainda (Task em estado SCHEDULED).</div>`
        : attempts.map(a => {
            const badge = a.outcome === "SUCCESS" ? "badge-succeeded" : (a.outcome === "MOVED_TO_DLQ" ? "badge-dead_letter" : "badge-scheduled");
            const widthPct = Math.max(8, Math.round(((a.durationMs || 1) / maxD) * 100));
            return `
                <div class="feed-item">
                    <div class="feed-top">
                        <span><strong>Tentativa #${a.attemptNumber}</strong> • <span class="badge ${badge}">${a.outcome}</span> ${a.statusCode ? `• HTTP ${a.statusCode}` : ""}</span>
                        <span>${a.durationMs}ms</span>
                    </div>
                    <div class="meter-track"><div class="meter-fill" style="width:${widthPct}%"></div></div>
                    ${a.traceparent ? `<div class="feed-headers">Child Span W3C: ${a.traceparent}</div>` : ""}
                    ${a.errorMessage ? `<div style="color:var(--accent-rose);font-family:var(--font-mono);font-size:11.5px;">${a.errorMessage}</div>` : ""}
                    ${a.responseSnippet ? `<div class="feed-headers">Resposta: ${a.responseSnippet}</div>` : ""}
                </div>
            `;
        }).join("");

    document.getElementById("inspector-content").innerHTML = `
        <div style="display:flex;flex-direction:column;gap:14px;">
            <div class="feed-item">
                <div><strong>ID:</strong> <span class="mono-cell">${task.id}</span> • <strong>Prioridade:</strong> ${task.priority || 0}</div>
                <div><strong>Root W3C traceparent:</strong> <span class="mono-cell">${task.traceparent}</span></div>
                <div><strong>Destino:</strong> <span class="mono-cell">${task.httpRequest.method} ${task.httpRequest.url}</span></div>
                <div><strong>Body:</strong> <code>${task.httpRequest.body || "(vazio)"}</code></div>
            </div>
            <div class="feed-list">${attemptsHtml}</div>
        </div>
    `;
    document.getElementById("modal-inspector").classList.add("open");
}

function openEditQueueModal() {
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
    document.getElementById("input-cb-threshold").value = q.circuitBreakerConfig ? q.circuitBreakerConfig.failureThreshold : 4;
    document.getElementById("input-cb-open-ms").value = q.circuitBreakerConfig ? q.circuitBreakerConfig.openDurationMs : 12000;
    document.getElementById("input-hmac-secret").value = (q.pushAuthConfig && q.pushAuthConfig.hmacSecret) || "";
    document.getElementById("input-dlq-webhook").value = q.deadLetterConfig.webhookUrl || "";
    document.getElementById("modal-queue").classList.add("open");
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

function connectSse() {
    try {
        const es = new EventSource("/api/v1/events/stream");
        es.addEventListener("open", () => {
            document.getElementById("sse-live-label").textContent = "SSE Live";
        });
        es.addEventListener("vortex", (e) => {
            try {
                const evt = JSON.parse(e.data);
                state.sseEvents.unshift(evt);
                if (state.sseEvents.length > 60) state.sseEvents.pop();
                renderSseConsole();
                if (evt.type === "CIRCUIT_STATE_CHANGED") {
                    showToast(evt.message, evt.message.includes("ABRIU"));
                }
                loadAllData();
            } catch (_err) {
                loadAllData();
            }
        });
        es.addEventListener("error", () => {
            document.getElementById("sse-live-label").textContent = "SSE Reconectando…";
        });
    } catch (_e) {
        // Fallback polling
    }
}

function setupListeners() {
    // Rail Navigation
    document.querySelectorAll(".rail-btn").forEach(btn => {
        btn.addEventListener("click", () => navigateToScreen(btn.getAttribute("data-screen")));
    });
    document.getElementById("btn-brand-logo").addEventListener("click", () => navigateToScreen("overview"));
    document.getElementById("overview-insight-card").addEventListener("click", () => navigateToScreen("chaos"));
    document.getElementById("btn-cta-open-chaos").addEventListener("click", () => navigateToScreen("chaos"));

    window.addEventListener("hashchange", () => {
        const key = (window.location.hash || "#/overview").replace("#/", "");
        navigateToScreen(key, false);
    });

    // Theme Toggle
    document.getElementById("btn-toggle-theme").addEventListener("click", () => {
        const current = document.documentElement.getAttribute("data-theme") || "light";
        applyTheme(current === "light" ? "dark" : "light");
    });

    // Global Queue Select
    document.getElementById("global-queue-select").addEventListener("change", (e) => {
        state.selectedQueueName = e.target.value;
        syncSimulatorInputsWithActiveQueue();
        loadAllData();
    });

    // Tasks Explorer Filters & Search
    document.querySelectorAll(".filter-pill").forEach(btn => {
        btn.addEventListener("click", () => {
            document.querySelectorAll(".filter-pill").forEach(b => b.classList.remove("active"));
            btn.classList.add("active");
            state.taskFilterState = btn.getAttribute("data-task-filter") || "";
            loadAllData();
        });
    });

    document.getElementById("input-task-search").addEventListener("input", (e) => {
        state.taskSearchQuery = e.target.value || "";
        renderTasksExplorerScreen();
    });

    document.getElementById("btn-tasks-purge").addEventListener("click", async () => {
        if (!state.selectedQueueName) return;
        const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(state.selectedQueueName)}/purge`, { method: "POST" });
        showToast(res.message);
        await loadAllData();
    });

    document.getElementById("btn-dlq-replay-all").addEventListener("click", async () => {
        if (!state.selectedQueueName) return;
        const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(state.selectedQueueName)}/replay-dlq`, { method: "POST" });
        showToast(res.message);
        await loadAllData();
    });

    // Interactive Backoff Simulator
    ["sim-min-backoff", "sim-max-backoff", "sim-max-doublings", "sim-max-attempts"].forEach(id => {
        document.getElementById(id).addEventListener("input", updateSimulatorPreview);
    });

    document.getElementById("btn-apply-sim-backoff").addEventListener("click", async () => {
        const active = getActiveQueueItem();
        if (!active) return;
        const q = active.queue;
        const minB = parseInt(document.getElementById("sim-min-backoff").value, 10) || 1000;
        const maxB = Math.max(minB, parseInt(document.getElementById("sim-max-backoff").value, 10) || 16000);
        const maxD = parseInt(document.getElementById("sim-max-doublings").value, 10) || 0;
        const maxA = parseInt(document.getElementById("sim-max-attempts").value, 10) || 5;
        await apiFetch(`/api/v1/queues/${encodeURIComponent(q.name)}`, {
            method: "PATCH",
            body: JSON.stringify({
                retryConfig: { ...q.retryConfig, minBackoffMs: minB, maxBackoffMs: maxB, maxDoublings: maxD, maxAttempts: maxA }
            })
        });
        showToast(`Curva de Backoff aplicada na fila '${q.name}'!`);
        await loadAllData();
    });

    // 8 Chaos Lab Scenarios
    document.getElementById("btn-scenario-success").addEventListener("click", async () => {
        const c = await enqueueScenarioTask({
            priority: 10,
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200&delayMs=110"), body: JSON.stringify({ scenario: "ZERO_TRUST_OK" }) }
        });
        showToast(`Task '${c.taskName}' disparada com HMAC-SHA256 & W3C traceparent!`);
    });

    document.getElementById("btn-scenario-backoff").addEventListener("click", async () => {
        const c = await enqueueScenarioTask({
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?failTimes=2&delayMs=90"), body: JSON.stringify({ scenario: "BACKOFF_2X_503" }) }
        });
        showToast(`Task '${c.taskName}' criada: falhará 2x com Backoff e sucederá na 3ª tentativa!`);
    });

    document.getElementById("btn-scenario-retry-after").addEventListener("click", async () => {
        const c = await enqueueScenarioTask({
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=429&failTimes=1&retryAfterSeconds=4"), body: JSON.stringify({ scenario: "RETRY_AFTER_4S" }) }
        });
        showToast(`Task '${c.taskName}' receberá HTTP 429 com Retry-After: 4s!`);
    });

    document.getElementById("btn-scenario-priority-batch").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        const batchId = Math.floor(Math.random() * 900 + 100);
        const tasks = [
            ...[1, 2, 3, 4].map(i => ({
                name: `batch-${batchId}-low-${i}`,
                priority: -10,
                httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200&delayMs=700"), body: JSON.stringify({ role: "LOW", item: i }) }
            })),
            ...[1, 2].map(i => ({
                name: `batch-${batchId}-CRITICAL-${i}`,
                priority: 20,
                httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200&delayMs=100"), body: JSON.stringify({ role: "CRITICAL", item: i }) }
            }))
        ];
        const res = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/batch`, { method: "POST", body: JSON.stringify({ tasks }) });
        showToast(`Lote de ${res.createdCount} tasks enviado! CRITICAL (20) fura a fila das LOW (-10).`);
    });

    document.getElementById("btn-scenario-circuit-trip").addEventListener("click", async () => {
        const q = state.selectedQueueName;
        if (!q) return;
        const batchId = Math.floor(Math.random() * 900 + 100);
        const tasks = [1, 2, 3, 4, 5, 6].map(i => ({
            name: `outage-${batchId}-${i}`,
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=503&delayMs=60"), body: JSON.stringify({ scenario: "OUTAGE", i }) }
        }));
        await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/batch`, { method: "POST", body: JSON.stringify({ tasks }) });
        showToast("Simulando queda downstream (6x 503): observe o Circuit Breaker abrir (OPEN)!");
    });

    document.getElementById("btn-scenario-tombstone").addEventListener("click", async () => {
        const detName = `order-dedup-${Math.floor(Date.now() / 10000)}`;
        try {
            await enqueueScenarioTask({ name: detName, httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200"), body: "{}" } });
            await enqueueScenarioTask({ name: detName, httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200"), body: "{}" } });
        } catch (err) {
            showToast(`Tombstone comprovada! 2ª requisição bloqueada: ${err.message}`, true);
        }
    });

    document.getElementById("btn-scenario-dlq").addEventListener("click", async () => {
        const c = await enqueueScenarioTask({
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=500&delayMs=80"), body: JSON.stringify({ scenario: "DLQ_EXHAUST" }) }
        });
        showToast(`Task '${c.taskName}' falhará até entrar em DEAD_LETTER e disparar o Webhook DLQ!`);
    });

    document.getElementById("btn-scenario-delayed").addEventListener("click", async () => {
        const c = await enqueueScenarioTask({
            delaySeconds: 20,
            priority: 10,
            httpRequest: { method: "POST", url: defaultMockWorkerUrl("?status=200"), body: JSON.stringify({ scenario: "DELAYED_20S" }) }
        });
        showToast(`Task '${c.taskName}' agendada para +20s no futuro!`);
    });

    // Logs & Observability Controls
    document.getElementById("btn-clear-sse").addEventListener("click", () => {
        state.sseEvents = [];
        renderSseConsole();
    });

    document.getElementById("btn-clear-worker-logs").addEventListener("click", async () => {
        await apiFetch("/api/v1/mock-worker/logs", { method: "DELETE" });
        await loadAllData();
    });

    document.getElementById("btn-copy-prom").addEventListener("click", async () => {
        if (!state.prometheusText) return;
        await navigator.clipboard.writeText(state.prometheusText).catch(() => {});
        showToast("Output Prometheus /metrics copiado para a área de transferência!");
    });

    // Modals: Queue, Task & Inspector
    const modalQueue = document.getElementById("modal-queue");
    document.getElementById("btn-global-new-queue").addEventListener("click", () => {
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

    const closeQueueModal = () => modalQueue.classList.remove("open");
    document.getElementById("btn-close-queue-modal").addEventListener("click", closeQueueModal);
    document.getElementById("btn-cancel-queue-modal").addEventListener("click", closeQueueModal);

    document.getElementById("form-queue").addEventListener("submit", async (e) => {
        e.preventDefault();
        const name = document.getElementById("input-queue-name").value.trim();
        const nonRetryableCodes = document.getElementById("input-non-retryable").value
            .split(",").map(s => parseInt(s.trim(), 10)).filter(n => !isNaN(n) && n >= 100 && n <= 599);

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
            pushAuthConfig: { hmacSecret: document.getElementById("input-hmac-secret").value.trim() || null },
            deadLetterConfig: { webhookUrl: document.getElementById("input-dlq-webhook").value.trim() || null },
            tombstoneTtlMs: parseInt(document.getElementById("input-tombstone-ttl").value, 10)
        };

        try {
            if (state.isEditingQueue) {
                await apiFetch(`/api/v1/queues/${encodeURIComponent(name)}`, { method: "PATCH", body: JSON.stringify(payload) });
                showToast(`Fila '${name}' atualizada em tempo real!`);
            } else {
                await apiFetch("/api/v1/queues", { method: "POST", body: JSON.stringify(payload) });
                state.selectedQueueName = name;
                showToast(`Fila '${name}' criada!`);
            }
            closeQueueModal();
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    const modalTask = document.getElementById("modal-task");
    document.getElementById("btn-global-new-task").addEventListener("click", () => {
        document.getElementById("input-task-name").value = "";
        document.getElementById("input-task-priority").value = "0";
        document.getElementById("input-task-url").value = defaultMockWorkerUrl("?status=200&delayMs=120");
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
            const c = await enqueueScenarioTask({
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
            showToast(`Task '${c.taskName}' agendada na fila '${c.queueName}'!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

    document.getElementById("btn-close-inspector-modal").addEventListener("click", () => {
        document.getElementById("modal-inspector").classList.remove("open");
    });
}

document.addEventListener("DOMContentLoaded", () => {
    initTheme();
    setupListeners();
    const initialRoute = (window.location.hash || "#/overview").replace("#/", "");
    navigateToScreen(initialRoute, false);
    connectSse();
    setInterval(loadAllData, 1500);
});
