// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.api.routes

import com.vortexmq.config.VortexConfig
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

fun Route.openApiRoutes() {
    get("/openapi.json") {
        call.respondText(
            text = OPENAPI_SPEC_JSON.replace("__VERSION__", VortexConfig.VERSION),
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK
        )
    }

    get("/docs") {
        call.respondText(
            text = SWAGGER_UI_HTML,
            contentType = ContentType.Text.Html,
            status = HttpStatusCode.OK
        )
    }
}

private val SWAGGER_UI_HTML = """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>VortexMQ API — Swagger UI</title>
  <link rel="icon" type="image/svg+xml" href="/favicon.svg" />
  <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@5.18.2/swagger-ui.css" />
  <style>
    body { margin: 0; background: #fafafa; }
    .swagger-ui .topbar { background-color: #18080e; border-bottom: 2px solid #be123c; }
    .swagger-ui .topbar .download-url-wrapper input[type=text] { border-color: #be123c; }
    .swagger-ui .info .title small.version-stamp { background-color: #be123c; }
  </style>
</head>
<body>
  <div id="swagger-ui"></div>
  <script src="https://unpkg.com/swagger-ui-dist@5.18.2/swagger-ui-bundle.js"></script>
  <script>
    window.onload = () => {
      SwaggerUIBundle({
        url: '/openapi.json',
        dom_id: '#swagger-ui',
        deepLinking: true,
        presets: [SwaggerUIBundle.presets.apis],
        layout: 'BaseLayout'
      });
    };
  </script>
</body>
</html>
""".trimIndent()

private val OPENAPI_SPEC_JSON = """
{
  "openapi": "3.1.0",
  "info": {
    "title": "VortexMQ HTTP Push Task Queue & Cron Scheduler API",
    "version": "__VERSION__",
    "description": "Self-hosted, single-binary HTTP Push Task Queue and Cron Scheduler with Token Bucket rate limiting, Circuit Breakers, W3C tracing, HMAC-SHA256 webhooks, and embedded SQLite WAL persistence."
  },
  "servers": [{ "url": "/" }],
  "components": {
    "securitySchemes": {
      "BearerAuth": { "type": "http", "scheme": "bearer" },
      "ApiKeyAuth": { "type": "apiKey", "in": "header", "name": "X-API-Key" },
      "SessionCookie": { "type": "apiKey", "in": "cookie", "name": "vortexmq_session" }
    }
  },
  "security": [{ "BearerAuth": [] }, { "ApiKeyAuth": [] }, { "SessionCookie": [] }],
  "paths": {
    "/api/v1/health": {
      "get": { "tags": ["Health"], "summary": "Service health status", "security": [], "responses": { "200": { "description": "Service is UP" } } }
    },
    "/api/v1/health/live": {
      "get": { "tags": ["Health"], "summary": "Liveness probe", "security": [], "responses": { "200": { "description": "LIVE" } } }
    },
    "/api/v1/health/ready": {
      "get": { "tags": ["Health"], "summary": "Readiness probe (DB + Scheduler)", "security": [], "responses": { "200": { "description": "READY" }, "503": { "description": "NOT_READY" } } }
    },
    "/api/v1/auth/status": {
      "get": { "tags": ["Auth"], "summary": "Authentication & mode status", "security": [], "responses": { "200": { "description": "Current auth configuration" } } }
    },
    "/api/v1/auth/login": {
      "post": { "tags": ["Auth"], "summary": "Superadmin login (sets HttpOnly session cookie)", "security": [], "responses": { "200": { "description": "Authenticated" }, "401": { "description": "Invalid credentials" } } }
    },
    "/api/v1/auth/logout": {
      "post": { "tags": ["Auth"], "summary": "Clear Superadmin session cookie", "security": [], "responses": { "200": { "description": "Logged out" } } }
    },
    "/api/v1/auth/me": {
      "get": { "tags": ["Auth"], "summary": "Inspect current session or API key identity", "security": [], "responses": { "200": { "description": "Identity info" } } }
    },
    "/api/v1/api-keys": {
      "get": { "tags": ["API Keys"], "summary": "List managed API keys", "responses": { "200": { "description": "API keys list" } } },
      "post": { "tags": ["API Keys"], "summary": "Create a new managed API key (secret returned once)", "responses": { "201": { "description": "API key created" } } }
    },
    "/api/v1/api-keys/{id}": {
      "delete": {
        "tags": ["API Keys"],
        "summary": "Revoke an API key",
        "parameters": [{ "name": "id", "in": "path", "required": true, "schema": { "type": "string" } }],
        "responses": { "200": { "description": "Revoked" }, "404": { "description": "Not found" } }
      }
    },
    "/api/v1/queues": {
      "get": { "tags": ["Queues"], "summary": "List all queues with live stats", "responses": { "200": { "description": "Queues list" } } },
      "post": { "tags": ["Queues"], "summary": "Create a new HTTP push queue", "responses": { "201": { "description": "Queue created" }, "409": { "description": "Already exists" } } }
    },
    "/api/v1/queues/{queueName}": {
      "get": { "tags": ["Queues"], "summary": "Get queue details and stats", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Queue details" } } },
      "patch": { "tags": ["Queues"], "summary": "Update queue rate limits, retry, circuit breaker or auth config", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Queue updated" } } },
      "delete": { "tags": ["Queues"], "summary": "Delete a queue and its tasks", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Queue deleted" } } }
    },
    "/api/v1/queues/{queueName}/tasks": {
      "get": { "tags": ["Tasks"], "summary": "List tasks in a queue", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Tasks list" } } },
      "post": { "tags": ["Tasks"], "summary": "Enqueue an HTTP push task with optional idempotency name & delay", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "201": { "description": "Task enqueued" }, "409": { "description": "Duplicate task / tombstone" } } }
    },
    "/api/v1/queues/{queueName}/tasks/batch": {
      "post": { "tags": ["Tasks"], "summary": "Batch enqueue up to 500 tasks", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "201": { "description": "Batch processed" } } }
    },
    "/api/v1/queues/{queueName}/tasks/replay-batch": {
      "post": { "tags": ["Tasks"], "summary": "Replay a selected batch of failed tasks", "parameters": [{ "name": "queueName", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Replay processed" } } }
    },
    "/api/v1/failures": {
      "get": { "tags": ["Observability"], "summary": "Grouped dead-letter tasks across all queues", "responses": { "200": { "description": "Failure groups" } } }
    },
    "/api/v1/attempts/recent": {
      "get": { "tags": ["Observability"], "summary": "Recent dispatch attempts across all queues", "parameters": [{ "name": "limit", "in": "query", "required": false, "schema": { "type": "integer" } }], "responses": { "200": { "description": "Attempts list" } } }
    },
    "/api/v1/metrics": {
      "get": { "tags": ["Observability"], "summary": "Aggregated operational metrics snapshot", "responses": { "200": { "description": "Metrics snapshot" } } }
    },
    "/api/v1/metrics/timeseries": {
      "get": { "tags": ["Observability"], "summary": "Per-minute metric buckets for sparklines and trends", "parameters": [{ "name": "minutes", "in": "query", "required": false, "schema": { "type": "integer" } }], "responses": { "200": { "description": "Metric buckets" } } }
    },
    "/api/v1/schedules": {
      "get": { "tags": ["Schedules"], "summary": "List recurring Cron schedules", "responses": { "200": { "description": "Schedules list" } } },
      "post": { "tags": ["Schedules"], "summary": "Create a recurring Cron schedule", "responses": { "201": { "description": "Schedule created" }, "409": { "description": "Already exists" } } }
    },
    "/api/v1/schedules/{name}": {
      "get": { "tags": ["Schedules"], "summary": "Get schedule by name", "parameters": [{ "name": "name", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Schedule details" } } },
      "patch": { "tags": ["Schedules"], "summary": "Update schedule expression, state (ACTIVE/PAUSED), or HTTP target", "parameters": [{ "name": "name", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Schedule updated" } } },
      "delete": { "tags": ["Schedules"], "summary": "Delete a schedule", "parameters": [{ "name": "name", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "200": { "description": "Schedule deleted" } } }
    },
    "/api/v1/schedules/{name}:trigger": {
      "post": { "tags": ["Schedules"], "summary": "Trigger a schedule immediately", "parameters": [{ "name": "name", "in": "path", "required": true, "schema": { "type": "string" } }], "responses": { "201": { "description": "Task enqueued" } } }
    },
    "/api/v1/events/stream": {
      "get": { "tags": ["Observability"], "summary": "Real-time Server-Sent Events (SSE) stream", "responses": { "200": { "description": "text/event-stream" } } }
    },
    "/metrics": {
      "get": { "tags": ["Observability"], "summary": "Prometheus metrics scrape endpoint", "responses": { "200": { "description": "Prometheus text format" } } }
    }
  }
}
""".trimIndent()
