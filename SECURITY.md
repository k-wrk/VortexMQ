# Security Policy

## Supported Versions

| Version | Supported |
|---|---|
| `0.1.x` | Yes |

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report them privately using GitHub Security Advisories:
1. Open the **Security** tab of the [k-wrk/VortexMQ](https://github.com/k-wrk/VortexMQ/security/advisories) repository.
2. Click **Report a vulnerability** and provide:
   - Affected VortexMQ version and deployment mode (`production` / `dev`)
   - Steps to reproduce or proof-of-concept
   - Expected impact

We aim to acknowledge reports within **48 hours** and provide a remediation timeline or coordinated disclosure plan within **7 days**.

## Production Security Recommendations

- Always run with `VORTEXMQ_MODE=production` and strong, high-entropy `VORTEXMQ_API_KEYS`.
- Rotate API keys regularly using comma-separated multi-key support (`VORTEXMQ_API_KEYS=new-key,old-key`).
- Keep `VORTEXMQ_DEMO_MODE=false` and `VORTEXMQ_ALLOW_PRIVATE_TARGETS=false` unless deploying inside a trusted private network with an explicit `VORTEXMQ_ALLOWED_TARGET_HOSTS` allowlist.
- Terminate TLS in front of VortexMQ (reverse proxy / Ingress) and enable `VORTEXMQ_REQUIRE_HTTPS_TARGETS=true` when dispatching to public endpoints.
