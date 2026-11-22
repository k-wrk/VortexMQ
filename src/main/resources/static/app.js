const state = {
    activeView: "view-overview",
    queues: [],
    selectedQueueName: null,
    selectedFilterState: "",
    isEditingQueue: false,
    tasks: [],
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
        const msg = (data && data.message) ? `[HTTP ${res.status}] ${data.message}` : `HTTP Error ${res.status}`;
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
    if (Math.abs(diff) < 800) return `now (${timeStr})`;
    if (diff > 0) return `in ${formatDurationMs(diff)} (${timeStr})`;
    return `${formatDurationMs(-diff)} ago (${timeStr})`;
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

        renderQueueSelectDropdown();
        renderTopStatusStrip();
        renderOverviewBento();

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

        if (state.activeView === "view-logs") {
            const promText = await fetch("/metrics").then(r => r.text()).catch(() => "");
            state.prometheusText = promText;
            const promBox = document.getElementById("prometheus-raw-box");
            if (promBox && promText) promBox.textContent = promText;
        }
    } catch (err) {
        console.error("Failed to load data:", err);
    }
}

function renderQueueSelectDropdown() {
    const select = document.getElementById("top-queue-select");
    if (!select) return;
    select.innerHTML = state.queues.map(item => {
        const q = item.queue;
        const selected = q.name === state.selectedQueueName ? "selected" : "";
        return `<option value="${q.name}" ${selected}>${q.name} (${q.state})</option>`;
    }).join("");
}

function renderTopStatusStrip() {
    const active = getActiveQueueItem();
    if (!active) return;

    const { queue, stats, activeTombstonesCount } = active;
    const cb = stats.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 4 };
    const isRunning = queue.state === "RUNNING" && cb.state !== "OPEN";

    const dot = document.getElementById("strip-status-dot");
    const statusText = document.getElementById("strip-status-text");
    const statusSub = document.getElementById("strip-status-sub");

    dot.className = isRunning ? "status-dot-ready" : "status-dot-paused";
    if (cb.state === "OPEN") {
        statusText.textContent = "Circuit Open";
        statusText.className = "status-value paused";
        statusSub.textContent = "Downstream protection active";
    } else if (queue.state === "PAUSED") {
        statusText.textContent = "Paused";
        statusText.className = "status-value paused";
        statusSub.textContent = "Ingestion active • Dispatch paused";
    } else {
        statusText.textContent = "Ready";
        statusText.className = "status-value ready";
        statusSub.textContent = "All systems operational • SSE Live";
    }

    const hasHmac = Boolean(queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret);
    document.getElementById("strip-queue-name").textContent = queue.name;
    document.getElementById("strip-queue-auth").textContent =
        `${hasHmac ? "HMAC-SHA256 Signed" : "Unsigned"} • SQLite WAL`;

    document.getElementById("strip-backlog-val").textContent =
        `${stats.scheduledCount} Scheduled • ${stats.succeededCount} OK`;
    document.getElementById("strip-tombstones-sub").textContent =
        `${activeTombstonesCount} Active Tombstones • ${stats.deadLetterCount} DLQ`;

    document.getElementById("strip-cb-val").textContent =
        `CB: ${cb.state} (${cb.consecutiveFailures}/${cb.failureThreshold})`;
    document.getElementById("strip-inflight-sub").textContent =
        `In-Flight (L): ${stats.inFlightCount} / ${queue.rateLimits.maxConcurrentDispatches} workers`;

    document.getElementById("strip-rate-val").textContent =
        `${queue.rateLimits.maxDispatchesPerSecond} dispatches/s`;
    document.getElementById("strip-tokens-sub").textContent =
        `Burst Tokens: ${stats.availableTokens.toFixed(1)} / ${queue.rateLimits.maxBurstSize}`;
}

function renderOverviewBento() {
    const active = getActiveQueueItem();
    if (!active) return;

    const { queue, stats, backoffSchedulePreview, activeTombstonesCount } = active;
    const cb = stats.circuitBreaker || { state: "CLOSED", consecutiveFailures: 0, failureThreshold: 4 };
    const hasHmac = Boolean(queue.pushAuthConfig && queue.pushAuthConfig.hmacSecret);
    const isSpinning = stats.inFlightCount > 0 || stats.dispatchingCount > 0 || stats.scheduledCount > 0;

    // 1. LEFT COLUMN: Pipeline Execution Checklist (7 stages)
    let healthyStages = 6;
    if (queue.state === "PAUSED") healthyStages--;
    if (cb.state === "OPEN") healthyStages--;
    if (!hasHmac) healthyStages--;
    const pctComplete = Math.round((healthyStages / 6) * 100);

    document.getElementById("checklist-pct-label").textContent = `${pctComplete}% Complete`;
    document.getElementById("checklist-progress-bar").style.width = `${pctComplete}%`;

    const stages = [
        {
            title: "1. Tombstone Deduplication Gate",
            sub: `${activeTombstonesCount} active tombstones • TTL ${formatDurationMs(queue.tombstoneTtlMs)}`,
            status: "ok",
            icon: `<rect x="4" y="4" width="16" height="16" rx="2"/><path d="M9 12l2 2 4-4"/>`
        },
        {
            title: "2. Priority & ETA Scheduler",
            sub: `ORDER BY priority DESC, schedule_time ASC (${stats.scheduledCount} queued)`,
            status: stats.scheduledCount > 0 ? "spin" : "ok",
            icon: `<line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><line x1="3" y1="6" x2="3.01" y2="6"/><line x1="3" y1="12" x2="3.01" y2="12"/><line x1="3" y1="18" x2="3.01" y2="18"/>`
        },
        {
            title: "3. Queue Circuit Breaker",
            sub: `State: ${cb.state} • Failures: ${cb.consecutiveFailures}/${cb.failureThreshold}`,
            status: cb.state === "CLOSED" ? "ok" : (cb.state === "HALF_OPEN" ? "spin" : "warn"),
            icon: `<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/>`
        },
        {
            title: "4. Token Bucket & Semaphore (L = λ × W)",
            sub: `Rate: ${queue.rateLimits.maxDispatchesPerSecond}/s • In-Flight: ${stats.inFlightCount}/${queue.rateLimits.maxConcurrentDispatches}`,
            status: stats.inFlightCount > 0 ? "spin" : "ok",
            icon: `<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>`
        },
        {
            title: "5. Zero-Trust HMAC-SHA256 & W3C Trace",
            sub: hasHmac ? "Cryptographic signing & Child Spans active" : "HMAC signing disabled on queue",
            status: hasHmac ? "ok" : "warn",
            icon: `<rect x="3" y="11" width="18" height="11" rx="2" ry="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>`
        },
        {
            title: "6. Two-Phase Backoff & Retry-After",
            sub: `maxDoublings=${queue.retryConfig.maxDoublings} • Cooperative 429/503 enabled`,
            status: "ok",
            icon: `<polyline points="22 12 18 12 15 21 9 3 6 12 2 12"/>`
        },
        {
            title: "7. Lease Reaper & Dead Letter Queue",
            sub: `Succeeded: ${stats.succeededCount} • DLQ: ${stats.deadLetterCount} tasks`,
            status: stats.deadLetterCount > 0 ? "warn" : (isSpinning ? "spin" : "ok"),
            icon: `<polygon points="5 3 19 12 5 21 5 3"/>`
        }
    ];

    document.getElementById("pipeline-checklist-container").innerHTML = stages.map(st => {
        const indicator = st.status === "ok"
            ? `<div class="check-circle-ok">✓</div>`
            : (st.status === "spin" ? `<div class="check-circle-spin"></div>` : `<div class="check-circle-warn">!</div>`);
        return `
            <div class="checklist-item">
                <div class="checklist-item-left">
                    <div class="checklist-icon">
                        <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9">
                            ${st.icon}
                        </svg>
                    </div>
                    <div style="min-width:0;">
                        <div class="checklist-text-title">${st.title}</div>
                        <div class="checklist-text-sub">${st.sub}</div>
                    </div>
                </div>
                ${indicator}
            </div>
        `;
    }).join("");

    // 2. CENTER COLUMN: Configuration Summary
    document.getElementById("config-flow-rows").innerHTML = `
        <div class="spec-row"><span class="spec-key">Dispatch Rate Limit (λ)</span><span class="spec-val">${queue.rateLimits.maxDispatchesPerSecond} tasks / sec</span></div>
        <div class="spec-row"><span class="spec-key">Token Bucket Burst Capacity</span><span class="spec-val">${stats.availableTokens.toFixed(1)} / ${queue.rateLimits.maxBurstSize} tokens</span></div>
        <div class="spec-row"><span class="spec-key">Max Concurrent In-Flight (L)</span><span class="spec-val">${stats.inFlightCount} / ${queue.rateLimits.maxConcurrentDispatches} workers</span></div>
        <div class="spec-row"><span class="spec-key">Tombstone Deduplication TTL</span><span class="spec-val">${formatDurationMs(queue.tombstoneTtlMs)}</span></div>
        <div class="spec-row"><span class="spec-key">Priority Contention Policy</span><span class="spec-val">CRITICAL (20) &gt; HIGH (10) &gt; LOW (-10)</span></div>
    `;

    const previewSteps = (backoffSchedulePreview || []).slice(0, 4);
    document.getElementById("config-backoff-table-body").innerHTML = previewSteps.length > 0
        ? previewSteps.map(s => `
            <tr>
                <td>Retry #${s.retryIndex + 1} (Attempt #${s.attemptNumber})</td>
                <td><span class="badge ${s.phase === "EXPONENTIAL" ? "badge-paused" : "badge-dispatching"}">${s.phase}</span></td>
                <td>+${formatDurationMs(s.baseDelayMs)}</td>
            </tr>
        `).join("")
        : `<tr><td colspan="3">Single attempt only (maxAttempts = 1)</td></tr>`;

    const nonRetryableText = (queue.retryConfig.nonRetryableStatusCodes || []).join(", ") || "None (Strict GCP Mode)";
    document.getElementById("config-security-rows").innerHTML = `
        <div class="spec-row"><span class="spec-key">Zero-Trust Payload Signature</span><span class="spec-val">${hasHmac ? "HMAC-SHA256 (t + taskId + body)" : "Unsigned"}</span></div>
        <div class="spec-row"><span class="spec-key">Distributed Tracing Standard</span><span class="spec-val">W3C traceparent (00-traceId-spanId-01)</span></div>
        <div class="spec-row"><span class="spec-key">Circuit Breaker Trip Threshold</span><span class="spec-val">${queue.circuitBreakerConfig.failureThreshold} failures → OPEN (${formatDurationMs(queue.circuitBreakerConfig.openDurationMs)})</span></div>
        <div class="spec-row"><span class="spec-key">Fail-Fast Non-Retryable Codes</span><span class="spec-val">${nonRetryableText}</span></div>
    `;

    // 3. RIGHT COLUMN: Semi-Circular Arc Gauge + Warnings
    const totalProcessed = stats.succeededCount + stats.deadLetterCount;
    let healthScore = 96;
    if (totalProcessed > 0) {
        healthScore = Math.max(35, Math.min(100, Math.round((stats.succeededCount / totalProcessed) * 100)));
    }
    if (cb.state === "OPEN") healthScore = Math.min(healthScore, 48);
    else if (cb.state === "HALF_OPEN") healthScore = Math.min(healthScore, 72);

    const arcLen = 261;
    const dashOffset = Math.round(arcLen * (1 - healthScore / 100));
    const arcEl = document.getElementById("sla-gauge-arc");
    if (arcEl) arcEl.setAttribute("stroke-dashoffset", String(dashOffset));

    document.getElementById("sla-gauge-pct").textContent = `${healthScore}%`;
    document.getElementById("sla-gauge-rating").textContent =
        healthScore >= 90 ? "Excellent" : (healthScore >= 70 ? "Degraded" : "Attention Needed");

    renderWarningsCard(queue, stats, cb);

    // 4. BOTTOM ROW: 3 SVG Visual Telemetry Cards
    renderBottomBackoffAreaChart(queue, backoffSchedulePreview);
    renderBottomLatencyRulerAndWave();
}

function renderWarningsCard(queue, stats, cb) {
    const warnings = [];

    if (cb.state === "OPEN") {
        warnings.push({
            title: "Circuit Breaker Tripped (OPEN)",
            desc: `${cb.consecutiveFailures} consecutive failures detected. Queue dispatches held until HALF_OPEN probe.`
        });
    } else if (cb.consecutiveFailures > 0) {
        warnings.push({
            title: "Transient Downstream Failures",
            desc: `${cb.consecutiveFailures} / ${cb.failureThreshold} consecutive failures recorded before Circuit Breaker trip.`
        });
    }

    if (stats.deadLetterCount > 0) {
        warnings.push({
            title: `Dead Letter Queue (${stats.deadLetterCount} Task${stats.deadLetterCount > 1 ? "s" : ""})`,
            desc: `Tasks exhausted maxAttempts (${queue.retryConfig.maxAttempts}). Use Replay DLQ to redrive.`
        });
    }

    if (queue.state === "PAUSED") {
        warnings.push({
            title: "Queue Dispatches Paused",
            desc: "New tasks are accepted into SQLite WAL but held until :resume is triggered."
        });
    }

    const tombstoneRejects = state.globalMetrics ? state.globalMetrics.tasksTombstoneRejectedTotal : 0;
    if (tombstoneRejects > 0) {
        warnings.push({
            title: `Tombstone Collisions Blocked (${tombstoneRejects})`,
            desc: "Duplicate task IDs were safely rejected with HTTP 409 Conflict."
        });
    }

    // Always show at least 2 informative architectural cards like the reference HMI
    if (warnings.length === 0) {
        warnings.push({
            title: "Little's Law Concurrency Guard Active",
            desc: `Semaphore capped at L=${queue.rateLimits.maxConcurrentDispatches} concurrent HTTP calls (${queue.rateLimits.maxDispatchesPerSecond} req/s).`
        });
        warnings.push({
            title: "Strict GCP Cloud Tasks Retry Mode",
            desc: `All non-2xx responses retry with 2-phase backoff up to ${queue.retryConfig.maxAttempts} attempts.`
        });
    }

    const alertCount = (cb.state !== "CLOSED" ? 1 : 0) + (stats.deadLetterCount > 0 ? stats.deadLetterCount : 0);
    document.getElementById("top-alert-badge").textContent = String(alertCount);
    document.getElementById("warnings-count-pill").textContent = `● ${warnings.length}`;

    document.getElementById("warnings-list-container").innerHTML = warnings.slice(0, 2).map(w => `
        <div class="warning-box">
            <div class="warning-box-title">
                <span class="warn-icon">▲</span>
                <span>${w.title}</span>
            </div>
            <div class="warning-box-desc">${w.desc}</div>
        </div>
    `).join("");
}

function renderBottomBackoffAreaChart(queue, steps) {
    const rc = queue.retryConfig;
    document.getElementById("chart-backoff-headline").textContent =
        `${rc.maxBackoffMs.toLocaleString("en-US")} ms`;
    document.getElementById("chart-backoff-badge").textContent =
        `↑ maxDoublings = ${rc.maxDoublings}`;

    const container = document.getElementById("svg-backoff-area-chart");
    if (!container) return;

    const pts = (steps && steps.length > 0)
        ? steps.slice(0, 5)
        : [
            { attemptNumber: 2, baseDelayMs: rc.minBackoffMs, phase: "EXPONENTIAL" },
            { attemptNumber: 3, baseDelayMs: rc.minBackoffMs * 2, phase: "EXPONENTIAL" },
            { attemptNumber: 4, baseDelayMs: rc.minBackoffMs * 4, phase: "LINEAR" }
        ];

    const maxVal = Math.max(...pts.map(p => p.baseDelayMs), 1000);
    const w = 360;
    const h = 135;
    const padL = 36;
    const padR = 18;
    const padT = 24;
    const padB = 24;
    const plotW = w - padL - padR;
    const plotH = h - padT - padB;

    const coords = pts.map((p, idx) => {
        const x = padL + (pts.length === 1 ? plotW / 2 : (idx / (pts.length - 1)) * plotW);
        const y = padT + plotH - ((p.baseDelayMs / maxVal) * plotH);
        return { x: Math.round(x), y: Math.round(y), label: `#${p.attemptNumber}`, val: formatDurationMs(p.baseDelayMs) };
    });

    // Smooth SVG cubic bezier path
    let pathD = `M ${coords[0].x} ${coords[0].y}`;
    for (let i = 0; i < coords.length - 1; i++) {
        const curr = coords[i];
        const next = coords[i + 1];
        const midX = Math.round((curr.x + next.x) / 2);
        pathD += ` C ${midX} ${curr.y}, ${midX} ${next.y}, ${next.x} ${next.y}`;
    }

    const areaD = `${pathD} L ${coords[coords.length - 1].x} ${padT + plotH} L ${coords[0].x} ${padT + plotH} Z`;
    const highlightIdx = Math.min(coords.length - 1, Math.floor(coords.length / 2));
    const hi = coords[highlightIdx];

    container.innerHTML = `
        <svg viewBox="0 0 ${w} ${h}" width="100%" height="100%">
            <defs>
                <linearGradient id="orangeAreaGrad" x1="0" y1="0" x2="0" y2="1">
                    <stop offset="0%" stop-color="#ff5a1f" stop-opacity="0.34"/>
                    <stop offset="100%" stop-color="#ff5a1f" stop-opacity="0.0"/>
                </linearGradient>
            </defs>
            <!-- Horizontal Grid Lines -->
            <line x1="${padL}" y1="${padT}" x2="${w - padR}" y2="${padT}" stroke="#22242b" stroke-width="1"/>
            <line x1="${padL}" y1="${padT + plotH / 2}" x2="${w - padR}" y2="${padT + plotH / 2}" stroke="#22242b" stroke-width="1"/>
            <line x1="${padL}" y1="${padT + plotH}" x2="${w - padR}" y2="${padT + plotH}" stroke="#2a2d36" stroke-width="1"/>

            <!-- Y Axis Labels -->
            <text x="2" y="${padT + 4}" fill="#686d78" font-size="9.5" font-family="JetBrains Mono">${formatDurationMs(maxVal)}</text>
            <text x="2" y="${padT + plotH / 2 + 3}" fill="#686d78" font-size="9.5" font-family="JetBrains Mono">${formatDurationMs(Math.round(maxVal / 2))}</text>
            <text x="2" y="${padT + plotH + 3}" fill="#686d78" font-size="9.5" font-family="JetBrains Mono">0ms</text>

            <!-- Gradient Area & Smooth Curve -->
            <path d="${areaD}" fill="url(#orangeAreaGrad)"/>
            <path d="${pathD}" fill="none" stroke="#ff5a1f" stroke-width="2.4" stroke-linecap="round"/>

            <!-- Data Nodes & X Axis Labels -->
            ${coords.map(c => `
                <circle cx="${c.x}" cy="${c.y}" r="3.8" fill="#15161a" stroke="#ff5a1f" stroke-width="2.2"/>
                <text x="${c.x}" y="${h - 6}" text-anchor="middle" fill="#8b909c" font-size="10" font-family="JetBrains Mono">${c.label}</text>
            `).join("")}

            <!-- Floating Orange Tooltip Pill -->
            <rect x="${hi.x - 28}" y="${Math.max(2, hi.y - 26)}" width="56" height="19" rx="5" fill="#ff5a1f"/>
            <text x="${hi.x}" y="${Math.max(15, hi.y - 13)}" text-anchor="middle" fill="#ffffff" font-size="10" font-weight="700" font-family="JetBrains Mono">+${hi.val}</text>
        </svg>
    `;
}

function renderBottomLatencyRulerAndWave() {
    const avgLatency = (state.globalMetrics && state.globalMetrics.averageDispatchLatencyMs > 0)
        ? Math.round(state.globalMetrics.averageDispatchLatencyMs)
        : 95;

    document.getElementById("ruler-center-readout").textContent = `${avgLatency} ms`;

    const container = document.getElementById("svg-latency-wave-chart");
    if (!container) return;

    const recentDurations = (state.workerLogs || [])
        .slice(0, 7)
        .reverse()
        .map(l => Math.max(25, l.simulatedDelayMs || avgLatency));

    while (recentDurations.length < 7) {
        recentDurations.push(avgLatency + ((recentDurations.length % 2 === 0) ? 18 : -14));
    }

    const maxD = Math.max(...recentDurations, 200);
    const w = 340;
    const h = 64;
    const padX = 18;
    const plotW = w - padX * 2;

    const pts = recentDurations.map((val, i) => {
        const x = Math.round(padX + (i / (recentDurations.length - 1)) * plotW);
        const y = Math.round(12 + (1 - Math.min(val, maxD) / maxD) * 34);
        return { x, y };
    });

    let pathD = `M ${pts[0].x} ${pts[0].y}`;
    for (let i = 0; i < pts.length - 1; i++) {
        const c = pts[i];
        const n = pts[i + 1];
        const mx = Math.round((c.x + n.x) / 2);
        pathD += ` C ${mx} ${c.y}, ${mx} ${n.y}, ${n.x} ${n.y}`;
    }

    container.innerHTML = `
        <svg viewBox="0 0 ${w} ${h}" width="100%" height="100%">
            <line x1="${padX}" y1="30" x2="${w - padX}" y2="30" stroke="#25272f" stroke-dasharray="3 3" stroke-width="1"/>
            <path d="${pathD}" fill="none" stroke="#ff5a1f" stroke-width="2" stroke-linecap="round"/>
            ${pts.map(p => `<circle cx="${p.x}" cy="${p.y}" r="3.2" fill="#ff5a1f"/>`).join("")}
        </svg>
    `;
}

function renderTasksTable() {
    const head = document.getElementById("tasks-table-head");
    head.innerHTML = `
        <tr>
            <th>Task Name (ID)</th>
            <th>Priority</th>
            <th>State</th>
            <th>HTTP Target</th>
            <th>Attempts</th>
            <th>W3C Trace ID</th>
            <th>Schedule / ETA</th>
            <th>Last Status / Error</th>
            <th>Actions</th>
        </tr>
    `;

    const tbody = document.getElementById("tasks-table-body");
    if (!state.tasks || state.tasks.length === 0) {
        tbody.innerHTML = `<tr><td colspan="9" class="empty-state">No tasks found for the selected filter.</td></tr>`;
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
            : (task.lastErrorMessage ? "Error" : "—");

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
                <td class="mono-cell">${task.attemptCount} / ${maxAttemptsLabel} (tot: ${task.totalExecutionCount})</td>
                <td class="mono-cell" title="traceparent: ${task.traceparent || ""}">${shortTraceId(task.traceparent)}</td>
                <td class="mono-cell">${formatRelativeTime(task.scheduleTimeMs)}</td>
                <td>
                    <div class="error-snippet" title="${task.lastErrorMessage || statusInfo}">
                        ${task.lastErrorMessage || statusInfo}
                    </div>
                </td>
                <td>
                    <div class="btn-group">
                        <button class="btn btn-sm" data-action="inspect" data-task="${task.taskName}" type="button">Inspect</button>
                        ${canRunNow ? `<button class="btn btn-sm btn-primary" data-action="run" data-task="${task.taskName}" type="button">:run</button>` : ""}
                        ${canReplay ? `<button class="btn btn-sm btn-warning" data-action="replay" data-task="${task.taskName}" type="button">:replay</button>` : ""}
                        ${canCancel ? `<button class="btn btn-sm btn-danger" data-action="cancel" data-task="${task.taskName}" type="button">Cancel</button>` : ""}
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
            <th>Reserved Task Name (Tombstone)</th>
            <th>Created At</th>
            <th>Expires At (Deduplication Window)</th>
            <th>Barrier Status</th>
        </tr>
    `;

    const tbody = document.getElementById("tasks-table-body");
    if (!state.tombstones || state.tombstones.length === 0) {
        tbody.innerHTML = `<tr><td colspan="5" class="empty-state">No active Tombstones in this queue.</td></tr>`;
        return;
    }

    tbody.innerHTML = state.tombstones.map(t => `
        <tr>
            <td class="mono-cell">${t.queueName}</td>
            <td class="mono-cell"><strong>${t.taskName}</strong></td>
            <td class="mono-cell">${formatRelativeTime(t.createdAtMs)}</td>
            <td class="mono-cell">${formatRelativeTime(t.expiresAtMs)}</td>
            <td><span class="badge badge-paused">BLOCKING DUPLICATES (HTTP 409)</span></td>
        </tr>
    `).join("");
}

function renderWorkerFeed() {
    const container = document.getElementById("worker-feed-container");
    if (!container) return;
    if (!state.workerLogs || state.workerLogs.length === 0) {
        container.innerHTML = `<div class="empty-state">No deliveries recorded by the Mock Worker yet.</div>`;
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
        container.innerHTML = `<div class="empty-state">Listening for real-time engine events... Trigger a scenario above!</div>`;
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

async function handleTaskRowAction(action, taskName) {
    const q = state.selectedQueueName;
    if (!q) return;

    try {
        if (action === "inspect") {
            const detail = await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`);
            openTaskInspectorModal(detail);
        } else if (action === "run") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/run`, { method: "POST" });
            showToast(`Immediate dispatch (:run) triggered for '${taskName}'!`);
            await loadAllData();
        } else if (action === "replay") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}/replay`, { method: "POST" });
            showToast(`DLQ Replay (:replay) triggered for '${taskName}'!`);
            await loadAllData();
        } else if (action === "cancel") {
            await apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks/${encodeURIComponent(taskName)}`, { method: "DELETE" });
            showToast(`Task '${taskName}' canceled (Tombstone preserved).`);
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

    const attemptsHtml = attempts.length === 0
        ? `<div class="empty-state">No execution attempts yet (Task waiting in SCHEDULED state).</div>`
        : attempts.map(a => {
            const badge = a.outcome === "SUCCESS"
                ? "badge-succeeded"
                : (a.outcome === "MOVED_TO_DLQ" ? "badge-dead_letter" : "badge-scheduled");
            return `
                <div class="feed-item" style="margin-bottom: 8px;">
                    <div class="feed-item-top">
                        <span>
                            <strong>Attempt #${a.attemptNumber}</strong> •
                            <span class="badge ${badge}">${a.outcome}</span>
                            ${a.statusCode ? `• HTTP ${a.statusCode}` : ""}
                        </span>
                        <span>Latency: ${a.durationMs}ms</span>
                    </div>
                    ${a.traceparent ? `<div class="feed-headers">Child Span W3C traceparent: ${a.traceparent}</div>` : ""}
                    ${a.errorMessage ? `<div style="color: var(--status-red); font-family: var(--font-mono); font-size: 12px;">${a.errorMessage}</div>` : ""}
                    ${a.responseSnippet ? `<div class="feed-headers">Worker Response: ${a.responseSnippet}</div>` : ""}
                </div>
            `;
        }).join("");

    container.innerHTML = `
        <div style="display: flex; flex-direction: column; gap: 12px;">
            <div class="config-group">
                <div class="config-group-title">Task Metadata, W3C Trace Context &amp; HTTP Push Payload</div>
                <div class="mono-cell" style="display: flex; flex-direction: column; gap: 5px;">
                    <div><strong>ID:</strong> ${task.id} • <strong>Priority:</strong> ${task.priority || 0}</div>
                    <div><strong>Root W3C traceparent (Ingestion):</strong> ${task.traceparent}</div>
                    <div><strong>State:</strong> ${task.state} (Current cycle: ${task.attemptCount} | Total executions: ${task.totalExecutionCount})</div>
                    <div><strong>Target:</strong> ${task.httpRequest.method} ${task.httpRequest.url}</div>
                    <div><strong>Body:</strong> <code>${task.httpRequest.body || "(empty)"}</code></div>
                </div>
            </div>
            <h4 style="font-size: 12px; text-transform: uppercase; color: var(--text-secondary);">
                W3C Spans &amp; Execution Attempts (${attempts.length})
            </h4>
            <div>${attemptsHtml}</div>
        </div>
    `;

    document.getElementById("modal-inspector").classList.add("open");
}

async function enqueueScenarioTask(options) {
    const q = state.selectedQueueName;
    if (!q) {
        showToast("Select or create a queue first.", true);
        return;
    }
    return apiFetch(`/api/v1/queues/${encodeURIComponent(q)}/tasks`, {
        method: "POST",
        body: JSON.stringify(options)
    });
}

function switchActiveView(targetViewId) {
    state.activeView = targetViewId;
    document.querySelectorAll(".nav-tab").forEach(b => {
        b.classList.toggle("active", b.getAttribute("data-target-view") === targetViewId);
    });
    document.querySelectorAll(".spa-view").forEach(v => {
        v.classList.toggle("active", v.id === targetViewId);
    });
    loadAllData();
}

function connectRealtimeSseStream() {
    try {
        const es = new EventSource("/api/v1/events/stream");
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
    } catch (_e) {
        // Fallback polling continues working
    }
}

function setupEventListeners() {
    // Top Navigation Tabs
    document.querySelectorAll(".nav-tab").forEach(btn => {
        btn.addEventListener("click", () => {
            switchActiveView(btn.getAttribute("data-target-view"));
        });
    });

    document.getElementById("btn-brand-home").addEventListener("click", () => switchActiveView("view-overview"));
    document.getElementById("btn-bell-alerts").addEventListener("click", () => switchActiveView("view-explorer"));
    document.getElementById("btn-view-all-warnings").addEventListener("click", () => switchActiveView("view-explorer"));

    // Queue Selector Dropdown
    document.getElementById("top-queue-select").addEventListener("change", (e) => {
        state.selectedQueueName = e.target.value;
        loadAllData();
    });

    // Filter Tabs in Explorer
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
            showToast(`Queue '${active.queue.name}' → ${action.toUpperCase()}`);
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
            showToast(`Circuit Breaker for '${q}' reset to CLOSED.`);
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

    // Quick Simulation Buttons in Overview Center Hub
    const runQuickOk = async () => {
        try {
            const created = await enqueueScenarioTask({
                priority: 10,
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=200&delayMs=110"),
                    body: JSON.stringify({ scenario: "ZERO_TRUST_PUSH_OK", timestamp: Date.now() })
                }
            });
            showToast(`Task '${created.taskName}' dispatched with HMAC-SHA256 & W3C traceparent!`);
            setTimeout(loadAllData, 220);
        } catch (err) {
            showToast(err.message, true);
        }
    };

    const runQuickBackoff = async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?failTimes=2&delayMs=90"),
                    body: JSON.stringify({ scenario: "BACKOFF_SELF_HEAL", failFirstAttempts: 2 })
                }
            });
            showToast(`Task '${created.taskName}' scheduled: will fail 2x with Backoff and succeed on attempt #3!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    };

    const runQuick429 = async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=429&failTimes=1&retryAfterSeconds=4"),
                    body: JSON.stringify({ scenario: "COOPERATIVE_RETRY_AFTER_4S" })
                }
            });
            showToast(`Task '${created.taskName}' received HTTP 429 with Retry-After: 4s (+4000ms cooperative backoff)!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    };

    document.getElementById("btn-quick-sim-ok").addEventListener("click", runQuickOk);
    document.getElementById("btn-quick-sim-backoff").addEventListener("click", runQuickBackoff);
    document.getElementById("btn-quick-sim-429").addEventListener("click", runQuick429);

    // 8 Chaos Lab Scenarios
    document.getElementById("btn-scenario-success").addEventListener("click", runQuickOk);
    document.getElementById("btn-scenario-backoff").addEventListener("click", runQuickBackoff);
    document.getElementById("btn-scenario-retry-after").addEventListener("click", runQuick429);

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
            showToast(`Batch of ${res.createdCount} tasks enqueued! CRITICAL (20) tasks jump ahead of LOW (-10).`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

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
            showToast("Simulating downstream outage (6x HTTP 503): watch Circuit Breaker trip to OPEN!");
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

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
            showToast(`Tombstone barrier proven! 1st accepted, 2nd rejected with: ${err.message}`, true);
            await loadAllData();
        }
    });

    document.getElementById("btn-scenario-dlq").addEventListener("click", async () => {
        try {
            const created = await enqueueScenarioTask({
                httpRequest: {
                    method: "POST",
                    url: defaultMockWorkerUrl("?status=500&delayMs=80"),
                    body: JSON.stringify({ scenario: "EXHAUST_TO_DLQ", errorSimulation: "DB_DOWN" })
                }
            });
            showToast(`Task '${created.taskName}' created: will fail with HTTP 500 until moving to DEAD_LETTER!`);
            await loadAllData();
        } catch (err) {
            showToast(err.message, true);
        }
    });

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
            showToast(`Task '${created.taskName}' scheduled +20s in the future (use :run in Explorer to force now)!`);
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
        document.getElementById("modal-queue-title").textContent = "Create New Queue";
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
        document.getElementById("modal-queue-title").textContent = `Configure Queue: ${q.name}`;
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
                showToast(`Queue '${name}' configuration updated in real time!`);
            } else {
                await apiFetch("/api/v1/queues", {
                    method: "POST",
                    body: JSON.stringify(payload)
                });
                state.selectedQueueName = name;
                showToast(`Queue '${name}' created!`);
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
            showToast(`Task '${created.taskName}' (priority=${priority}) scheduled in '${created.queueName}'!`);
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
